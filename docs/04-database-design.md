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

- **Boleto necesita saber a qué reserva pertenece.** Para decidir si un `hold` venció hay que llegar al plazo guardado en la reserva, y el documento de diseño no incluía esa relación. Se resuelve en el modelo conceptual.

## 2. Modelo conceptual

```mermaid
erDiagram
    EVENTO ||--o{ BOLETO : tiene
    EVENTO ||--o{ RESERVA : recibe
    RESERVA |o--o{ BOLETO : aparta
    RESERVA ||--o| MENSAJE_OUTBOX : genera
```

| Relación | Cardinalidad | Nota |
| --- | --- | --- |
| Evento - Boleto | 1 a N | N es la capacidad del evento |
| Evento - Reserva | 1 a N | Todos los boletos de una reserva son del mismo evento |
| Reserva - Boleto | 0..1 a 0..3 | Un boleto `disponible` no tiene reserva; al liberarse, pierde la que tenía |
| Reserva - Mensaje outbox | 1 a 0..1 | Solo existe si se solicitó el pago |

### Decisiones

- **La relación vive en el boleto (`boleto.reserva_id`), sin tabla intermedia.** El estado que decide la concurrencia queda en la misma fila que se bloquea. No hace falta historial: los boletos son intercambiables y la reserva conserva `cantidad`. Se revisaría si hubiera butacas numeradas o reembolsos parciales.
- **La reserva guarda el `importe` total.** Es un hecho histórico: si el precio del evento cambiara, lo cobrado y lo que haya que reembolsar no deben cambiar. El desglose por boleto queda fuera de alcance porque no hay descuentos.
- **No hay tabla de compradores.** La reserva guarda `comprador_id`, el `sub` del token de Keycloak. El sistema no tiene datos propios del comprador. Se pierde la integridad referencial y, si se recreara el realm, las reservas anteriores quedarían huérfanas. Si hiciera falta correo o perfil, se agregaría con una migración.

## 3. Modelo lógico

Tablas y columnas en `snake_case` y en singular. Las restricciones y los índices se definen en las secciones siguientes.

### `evento`

| Columna | Tipo | Nulo | Nota |
| --- | --- | --- | --- |
| `id` | `UUID` | No | Clave primaria |
| `nombre` | `VARCHAR(150)` | No | |
| `fecha` | `TIMESTAMPTZ` | No | |
| `venue` | `VARCHAR(150)` | No | |
| `capacidad` | `INTEGER` | No | |
| `precio` | `NUMERIC(10,2)` | No | |

### `reserva`

| Columna | Tipo | Nulo | Nota |
| --- | --- | --- | --- |
| `id` | `UUID` | No | Clave primaria |
| `comprador_id` | `UUID` | No | `sub` del token |
| `evento_id` | `UUID` | No | FK a `evento` |
| `estado` | `VARCHAR(20)` | No | `activa`, `en_pago`, `pagada`, `rechazada`, `expirada`, `requiere_reembolso` |
| `cantidad` | `INTEGER` | No | |
| `importe` | `NUMERIC(12,2)` | No | Total al momento de reservar |
| `expira_en` | `TIMESTAMPTZ` | No | Límite para solicitar el pago |
| `pago_solicitado_en` | `TIMESTAMPTZ` | Sí | Inicio del límite de 5 minutos |
| `clave_idempotencia` | `UUID` | Sí | Se genera al solicitar el pago |

### `boleto`

| Columna | Tipo | Nulo | Nota |
| --- | --- | --- | --- |
| `id` | `BIGINT` autogenerado | No | Clave primaria |
| `evento_id` | `UUID` | No | FK a `evento` |
| `reserva_id` | `UUID` | Sí | FK a `reserva`; nulo si está disponible |
| `estado` | `VARCHAR(20)` | No | `disponible`, `hold`, `en_pago`, `vendido` |

### `mensaje_outbox`

| Columna | Tipo | Nulo | Nota |
| --- | --- | --- | --- |
| `id` | `BIGINT` autogenerado | No | Clave primaria |
| `reserva_id` | `UUID` | No | FK a `reserva` |
| `contenido` | `JSONB` | No | |
| `publicado_en` | `TIMESTAMPTZ` | Sí | Nulo mientras está pendiente |

### Decisiones

- **Claves.** `UUID` versión 7, generado por la aplicación, en lo que viaja por la API (`evento`, `reserva`). `BIGINT` en las tablas internas. El UUID dificulta adivinar ids, pero el acceso se controla validando al dueño.
- **Dinero.** `NUMERIC`, exacto; en Java, `BigDecimal`. Se descartó el punto flotante por impreciso y los enteros en centavos por el riesgo de olvidar la conversión.
- **Fechas.** `TIMESTAMPTZ`, que representa un instante sin depender de la zona horaria de cada máquina; en Java, `Instant`.
- **Estados.** `VARCHAR` con `CHECK`. Los define el código, así que una tabla catálogo no evitaría desplegar y un `ENUM` de PostgreSQL no permite quitar valores.
- **Redundancias deliberadas.** `reserva.cantidad` y `reserva.evento_id` podrían deducirse de sus boletos mientras los tiene, pero deben conservarse cuando se liberan.

## 4. Integridad

La base debe rechazar datos inválidos aunque el código tenga un error. Además de las claves primarias, las FK y los `NOT NULL` del modelo lógico:

### Reglas de una fila

| Tabla | Restricción | Regla |
| --- | --- | --- |
| `evento` | `ck_evento_capacidad` | `capacidad > 0` |
| `evento` | `ck_evento_precio` | `precio > 0` |
| `reserva` | `ck_reserva_estado` | `estado` es uno de los valores definidos |
| `reserva` | `ck_reserva_cantidad` | `cantidad` entre 1 y 3 |
| `reserva` | `ck_reserva_importe` | `importe > 0` |
| `reserva` | `ck_reserva_pago_completo` | `clave_idempotencia` y `pago_solicitado_en` son ambos nulos o ambos no nulos |
| `reserva` | `ck_reserva_pago_estado` | En `activa` son nulos; en `en_pago`, `pagada`, `rechazada` y `requiere_reembolso` son obligatorios; en `expirada`, cualquiera |
| `boleto` | `ck_boleto_estado` | `estado` es uno de los valores definidos |
| `boleto` | `ck_boleto_reserva` | `reserva_id` es nulo si y solo si `estado` es `disponible` |

### Reglas entre filas o tablas

| Restricción | Definición | Qué impide |
| --- | --- | --- |
| `uq_reserva_id_evento` | Único `reserva (id, evento_id)` | Es el destino de la FK compuesta |
| `fk_boleto_reserva` | `boleto (reserva_id, evento_id)` referencia a `reserva (id, evento_id)` | Un boleto de un evento en una reserva de otro. No se comprueba si `reserva_id` es nulo |
| `uq_reserva_en_curso` | Índice único parcial `(comprador_id, evento_id)` en `activa` y `en_pago` | Dos reservas en curso (RF-11, [ADR-0002](adr/0002-indice-unico-parcial-reserva-en-curso.md)) |
| `uq_reserva_clave` | Único `reserva (clave_idempotencia)` | Dos reservas con la misma clave |
| `uq_outbox_reserva` | Único `mensaje_outbox (reserva_id)` | Dos mensajes de pago para una reserva |

Las restricciones llevan nombre para que la aplicación pueda reconocer cuál se violó; por ejemplo, `uq_reserva_en_curso` se responde con `409`.

### Lo que la base no garantiza

| Regla | Quién la protege | Por qué |
| --- | --- | --- |
| Capacidad máxima de 1,000 boletos por evento (configurable) | Validación de la API (`400`) | Es un límite por recursos gratuitos, no una regla de negocio |
| Los boletos de un evento no superan su capacidad | Transacción de creación y pruebas | Cruza varias filas; exigiría triggers |
| Una reserva en curso tiene tantos boletos como `cantidad` | Transacción de reserva y pruebas | Igual que la anterior |
| Un `hold` vencido cuenta como disponible | Consultas | Depende del tiempo y de otra tabla; un `CHECK` solo se evalúa al escribir |

### Pendiente para la prueba en papel

- Definir en qué estado queda una reserva cuyo `en_pago` supera los 5 minutos sin respuesta.
