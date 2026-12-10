# Diseño de base de datos - Sistema de Reservas y Venta de Boletos

*Fecha: 2026-12-09 · Estado: en progreso*

Este documento detalla el esquema de PostgreSQL que implementa el [documento de diseño](03-system-design.md). Se construye por pasos, guiado por los accesos reales a los datos.

## 1. Patrones de acceso

| ID | Operación | Origen | Lee / escribe | Frecuencia | Garantía que necesita |
| --- | --- | --- | --- | --- | --- |
| A1 | Crear un evento y sus boletos | `POST /eventos` | Inserta 1 evento y N boletos | Muy baja | Atómica: no existe un evento a medias |
| A2 | Listar eventos con su disponibilidad | `GET /eventos` | Lee eventos y cuenta boletos disponibles por evento | Alta (amortiguada por el cache) | No escribe; puede ir atrasada hasta el TTL |
| A3 | Reservar boletos | `POST /reservas` | Expira la reserva vencida del comprador, bloquea N boletos disponibles y crea la reserva | Media, con picos de competencia | Sin sobreventa, todo o nada y una reserva en curso por comprador y evento |
| A4 | Contar los boletos que quedan | Respuesta `409` de `POST /reservas` | Cuenta boletos disponibles de un evento | Baja | Informativa: puede cambiar al instante siguiente |
| A5 | Solicitar el pago | `POST /reservas/{id}/pago` | Lee la reserva; actualiza reserva y boletos e inserta en el outbox | Media | Atómica; solo el dueño y con la reserva vigente |
| A6 | Publicar mensajes pendientes | Publicador del outbox | Lee los mensajes sin publicar y los marca como publicados | Periódica | No perder mensajes; puede haber duplicados |
| A7 | Procesar el resultado del pago | Consumidor | Lee la reserva por id; actualiza reserva y boletos | Media | Idempotente |
| A8 | Expirar reservas vencidas | Tarea de expiración | Busca reservas `activa` o `en_pago` fuera de plazo y libera sus boletos | Periódica | No pisa un pago que está cambiando de estado |
| A9 | Consultar una reserva | `GET /reservas/{id}` | Lee la reserva por id y dueño | Media (consulta periódica tras pagar) | Una reserva ajena responde `404` |

La frecuencia es una estimación relativa, no una medición.

### Qué cuenta como boleto disponible

A2, A3 y A4 comparten la misma definición, que debe escribirse una sola vez en lo posible:

- está `disponible`, o
- está en `hold` y su reserva ya venció, o
- está en `en_pago` y su reserva superó los 5 minutos sin respuesta.

### Hallazgos

- **Boleto necesita saber a qué reserva pertenece.** Para decidir si un `hold` venció hay que llegar al plazo guardado en la reserva, y el modelo del documento de diseño no incluye esa relación. Se resuelve en el modelo conceptual.
