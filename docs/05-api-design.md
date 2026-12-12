# Diseño de la API - Sistema de Reservas y Venta de Boletos

*Fecha: 2026-12-12 · Estado: en diseño*

Este documento define el **contrato** de la API antes de implementarla (design-first). Parte de la tabla de endpoints del [diseño del sistema](03-system-design.md#4-interfaz-de-la-api), la detalla y cierra sus preguntas abiertas. Los requisitos están en la [especificación](01-spec.md) y el modelo de datos en el [diseño de base de datos](04-database-design.md).

Proceso seguido:

1. Recursos
2. Operaciones
3. Contratos
4. Errores
5. Convenciones transversales
6. Seguridad en el contrato
7. Contrato ejecutable (OpenAPI) y prueba en papel

## 1. Recursos

**Criterio.** Un recurso se expone si el cliente tiene algo que hacer con él (operaciones propias) o algo que leer por separado. Todo lo expuesto se vuelve contrato: agregar un recurso después es barato, retirarlo rompe a los clientes.

| Concepto | ¿Se expone? | Razón |
| --- | --- | --- |
| Evento | Sí | El organizador lo crea y cualquier visitante lo consulta |
| Reserva | Sí | El comprador la crea y consulta su estado y el resultado del pago |
| Boleto | No | No hay butacas ni operaciones a nivel boleto; el comprador pide y ve una **cantidad**, no boletos concretos |
| Mensaje outbox | No | Detalle interno de la entrega de mensajes |
| Pago | Sí, como **sub-recurso singleton** de la reserva | Ver abajo |

### El pago es un singleton de la reserva

- Una reserva tiene como máximo **un** pago: la clave de idempotencia se genera una sola vez y un rechazo del proveedor es un estado final (el comprador no reintenta). Por eso la URI es `/reservas/{id}/pago`, en singular. Un `/pagos` en plural sugeriría varios pagos por reserva, y el modelo no lo permite.
- El pago no tiene tabla propia y su resultado ya es visible en el estado de la reserva (`pagada`, `rechazada`, `requiere_reembolso`), lo que cubre RF-10. No se agrega un `GET .../pago` hasta que un cliente lo necesite.
- Los "3 intentos" del diseño son reintentos técnicos del consumidor ante fallos temporales; el comprador no participa.

### Solicitar el pago dos veces (cierra el riesgo #2 del diseño)

Si `POST /reservas/{id}/pago` se recibe cuando la reserva **ya está en `en_pago`**, responde `202 Accepted` con el mismo `Location`, sin crear ni cambiar nada. La operación es idempotente.

**Razonamiento.** El cliente no puede saber si su primera petición llegó (una conexión cortada, un doble clic). Con una respuesta idempotente el reintento siempre es seguro y no exige lógica especial. Un `409` obligaría al cliente a interpretar como "todo va bien" lo que parece un error.

**Frontera.** Si la reserva está `pagada`, `rechazada`, `expirada` o `requiere_reembolso`, la solicitud ya no tiene sentido y responde `409`.

## Decisiones pendientes

- Idempotencia de `POST /reservas` ante un reintento del cliente (paso 2).
