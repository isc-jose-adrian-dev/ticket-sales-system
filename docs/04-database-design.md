# Diseño de base de datos - Sistema de Reservas y Venta de Boletos

*Fecha: 2026-12-09 · Última actualización: 2026-12-22 · Estado: diseñado, sin implementar*

Este documento detalla el esquema de PostgreSQL que implementa el [documento de diseño](03-system-design.md). Se construye por pasos, guiado por los accesos reales a los datos.

## 1. Patrones de acceso

| ID | Operación | Origen | Lee / escribe | Frecuencia | Garantía que necesita |
| --- | --- | --- | --- | --- | --- |
| A1 | Crear un evento y sus boletos | `POST /eventos` | Inserta 1 evento y N boletos | Muy baja | Atómica: no existe un evento a medias |
| A2 | Listar eventos con su disponibilidad | `GET /eventos` | Lee los eventos que no han pasado (`fecha` posterior a ahora) y cuenta boletos disponibles por evento, de una página a la vez (cursor sobre `fecha` e `id`) | Alta (amortiguada por el cache) | No escribe; puede ir atrasada hasta el TTL |
| A3 | Reservar boletos | `POST /reservas` | Pone al día la reserva vencida del comprador (`activa` a `expirada`, o `en_pago` pasados 5 minutos a `pago_sin_confirmar`), busca su reserva en curso (un reintento la recibe de vuelta), comprueba que el evento exista y no haya pasado, bloquea N boletos disponibles y crea la reserva | Media, con picos de competencia | Sin sobreventa, todo o nada y una reserva en curso por comprador y evento |
| A4 | Contar los boletos que quedan | Respuesta `409` de `POST /reservas` | Cuenta boletos disponibles de un evento | Baja | Informativa: puede cambiar al instante siguiente |
| A5 | Solicitar el pago | `POST /reservas/{id}/pago` | Lee la reserva; actualiza reserva y boletos e inserta en el outbox | Media | Atómica; solo el dueño y con la reserva vigente |
| A6 | Publicar mensajes pendientes | Publicador del outbox | Lee los mensajes sin publicar y los marca como publicados | Periódica | No perder mensajes; puede haber duplicados |
| A7 | Procesar el resultado del pago | Consumidor | Lee la reserva por id; actualiza reserva y boletos | Media | Idempotente |
| A8 | Expirar reservas vencidas | Tarea de expiración | Busca reservas `activa` (pasan a `expirada`) o `en_pago` (pasan a `pago_sin_confirmar`) fuera de plazo y libera sus boletos | Periódica | No pisa un pago que está cambiando de estado |
| A9 | Consultar una reserva | `GET /reservas/{id}` | Lee la reserva por id y dueño | Media (consulta periódica tras pagar) | Una reserva ajena responde `404` |
| A10 | Consultar un evento | `GET /eventos/{id}` | Lee un evento por id, aunque ya haya pasado, y cuenta sus boletos disponibles | Media | No escribe; puede ir atrasada respecto de los boletos |

La frecuencia es una estimación relativa, no una medición.

### Qué cuenta como boleto disponible

A2, A3, A4 y A10 comparten la misma definición, que debe escribirse una sola vez en lo posible:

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

- **La relación vive en el boleto (`boleto.reserva_id`), sin tabla intermedia.** El estado que decide la concurrencia queda en la misma fila que se bloquea. No hace falta historial: los boletos son intercambiables y la reserva conserva `cantidad`. Se revisaría si hubiera butacas numeradas o reembolsos parciales. Ver [ADR-0007](adr/0007-fk-en-boleto-hacia-reserva.md).
- **La reserva guarda el `importe` total.** Es un hecho histórico: si el precio del evento cambiara, lo cobrado y lo que haya que reembolsar no deben cambiar. El desglose por boleto queda fuera de alcance porque no hay descuentos.
- **No hay tabla de compradores.** La reserva guarda `comprador_id`, el `sub` del token de Keycloak. El sistema no tiene datos propios del comprador. Se pierde la integridad referencial y, si se recreara el realm, las reservas anteriores quedarían huérfanas. Si hiciera falta correo o perfil, se agregaría con una migración. Ver [ADR-0009](adr/0009-comprador-sin-tabla-propia.md).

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
| `estado` | `VARCHAR(20)` | No | `activa`, `en_pago`, `pago_sin_confirmar`, `pagada`, `rechazada`, `expirada`, `requiere_reembolso` |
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
- **Dinero.** `NUMERIC`, exacto; en Java, `BigDecimal`. Se descartó el punto flotante por impreciso y los enteros en centavos por el riesgo de olvidar la conversión. La moneda es siempre MXN y no se guarda en una columna; en la API los montos viajan como número decimal con dos decimales (ver el [diseño de la API](05-api-design.md#51-dinero)).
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
| `reserva` | `ck_reserva_pago_estado` | En `activa` son nulos; en `en_pago`, `pago_sin_confirmar`, `pagada`, `rechazada` y `requiere_reembolso` son obligatorios; en `expirada`, cualquiera |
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
| La `fecha` de un evento es posterior al momento de su creación | Validación de la API (`400`) | Depende del reloj; un `CHECK` solo se evalúa al escribir |
| Los boletos de un evento no superan su capacidad | Transacción de creación y pruebas | Cruza varias filas; exigiría triggers |
| Una reserva en curso tiene tantos boletos como `cantidad` | Transacción de reserva y pruebas | Igual que la anterior |
| Un `hold` vencido cuenta como disponible | Consultas | Depende del tiempo y de otra tabla; un `CHECK` solo se evalúa al escribir |

## 5. Índices

Las claves primarias y las restricciones únicas del paso 4 ya crean sus índices. Se añaden solo los que responden a un acceso de la sección 1.

| Índice | Definición | Accesos | Razón |
| --- | --- | --- | --- |
| `ix_boleto_evento_estado` | `boleto (evento_id, estado)` | A2, A3, A4, A10 | Buscar y contar boletos de un evento |
| `ix_evento_fecha_id` | `evento (fecha, id)` | A2 | Listar los eventos futuros por fecha, con paginación por cursor |
| `ix_boleto_reserva` | `boleto (reserva_id)` donde `reserva_id` no es nulo | A5, A7, A8 | Actualizar los boletos de una reserva; las FK no crean índice |
| `ix_reserva_activa_vence` | `reserva (expira_en)` donde `estado = 'activa'` | A8 | Holds vencidos |
| `ix_reserva_en_pago_desde` | `reserva (pago_solicitado_en)` donde `estado = 'en_pago'` | A8 | Pagos sin respuesta en 5 minutos |
| `ix_outbox_pendiente` | `mensaje_outbox (id)` donde `publicado_en` es nulo | A6 | Mensajes por publicar, del más antiguo al más nuevo |

Los índices parciales solo contienen las filas que la consulta necesita, así que no crecen con el historial.

**No se indexa** `reserva.evento_id` (ningún acceso filtra solo por él). A9 y A10 usan la clave primaria. `evento` sí lleva un índice por `(fecha, id)`: no hay un tope de cuántos eventos se pueden crear y el listado se pagina por cursor sobre esas columnas.

**Por verificar** con `EXPLAIN ANALYZE` cuando haya datos: que A2, que ordena los eventos por fecha y cuenta los boletos de los de la página, aproveche los índices. El costo asumido es que cada cambio de `estado` en un boleto actualiza `ix_boleto_evento_estado`.

## 6. Concurrencia y transacciones

Aislamiento `READ COMMITTED`, el predeterminado de PostgreSQL. La seguridad la dan los bloqueos de fila, las condiciones en el `WHERE` y las restricciones del paso 4.

### Tomar boletos (A3)

`SELECT ... FOR UPDATE SKIP LOCKED` sobre las filas de `boleto` ([ADR-0001](adr/0001-skip-locked-para-reservar-boletos.md)), y `uq_reserva_en_curso` contra dos peticiones del mismo comprador. Antes de tomar boletos se busca la reserva en curso del comprador, para que un reintento la reciba de vuelta; si el índice rechaza la inserción por una carrera, se deshace la transacción y se repite esa búsqueda, que ahora sí la encuentra.

### Cambios de estado de una reserva

Cada transición es una **actualización condicional**: el `WHERE` incluye el estado de origen y el plazo, y se revisan las filas modificadas ([ADR-0008](adr/0008-actualizaciones-condicionales-con-plazo.md)). Se descartaron leer y después escribir (el último gana) y el bloqueo optimista con `version` (obliga a capturar y reintentar).

| Transición | Condición | Si modifica 0 filas |
| --- | --- | --- |
| `activa` a `en_pago` (A5) | Dentro de `expira_en` | Se relee la reserva: si está `en_pago` dentro de sus 5 minutos es un reintento (`202`); si expiró, terminó o venció ese plazo, no se acepta el pago (`409`) |
| `activa` a `expirada` (A3, A8) | Pasado `expira_en` | No hacer nada |
| `en_pago` a `pagada` o `rechazada` (A7) | Dentro de los 5 minutos | Ver abajo |
| `en_pago` a `pago_sin_confirmar` (A3, A7, A8) | Pasados los 5 minutos | No hacer nada; el consumidor (A7) relee la reserva y sigue según su estado |
| `pago_sin_confirmar` a `requiere_reembolso` o `expirada` (A7) | El proveedor confirma o descarta el cobro | No hacer nada: otro proceso ya lo resolvió |

A3 pone al día también el `en_pago` vencido del comprador: `uq_reserva_en_curso` incluye `en_pago` y un índice parcial no compara contra la hora, así que, si la tarea no corrió, esa reserva seguiría bloqueando una nueva aunque ya no cuente como "en curso" ([ADR-0017](adr/0017-estado-pago-sin-confirmar.md)).

Marcar `pagada` o `rechazada` y pasar a `pago_sin_confirmar` usan condiciones de plazo opuestas, así que el resultado no depende de quién llegue primero. El reloj es el de la base de datos.

**Cobro exitoso fuera de plazo:** el consumidor nunca lo descarta. Marca `requiere_reembolso` desde `en_pago` o `pago_sin_confirmar`, y libera los boletos que aún sean de esa reserva.

**Rechazo fuera de plazo:** no hubo cobro, así que la reserva no pasa a `rechazada`. Si sigue en `en_pago`, pasa primero a `pago_sin_confirmar` y libera sus boletos; de `pago_sin_confirmar` pasa a `expirada`.

### Reglas de toda transacción que cambia estados

1. Actualizar primero `reserva` y después `boleto`, para evitar deadlocks.
2. Al vender o pasar a `en_pago`, los boletos modificados deben ser igual a `cantidad`; si no, se deshace todo.
3. No llamar al proveedor de pagos dentro de una transacción: mantendría filas bloqueadas mientras responde.

## 7. Migraciones

El esquema crece con migraciones de Flyway incrementales: cada tarea agrega solo lo que usa. Una migración integrada a `main` no se edita; los errores se corrigen con una nueva.

| Orden previsto | Tarea | Contenido |
| --- | --- | --- |
| `V1__crear_evento` | T09 | Tabla `evento` y sus restricciones |
| `V2__crear_boleto` | T11 | Tabla `boleto` sin `reserva_id`, `ck_boleto_estado` e `ix_boleto_evento_estado` |
| `V3__crear_reserva` | T13 | Tabla `reserva` sin las columnas de pago, `boleto.reserva_id`, `ck_boleto_reserva`, la FK compuesta e `ix_boleto_reserva` |
| `V4__indice_evento_fecha` | T12 | `ix_evento_fecha_id` |
| `V5__unica_reserva_en_curso` | T14 | `uq_reserva_en_curso` |
| `V6__indice_reserva_vencida` | T15 | `ix_reserva_activa_vence` |
| `V7__agregar_pago_y_outbox` | T16 | Columnas de pago y sus restricciones, tabla `mensaje_outbox` |
| `V8__indice_outbox_pendiente` | T28 | `ix_outbox_pendiente` |
| `V9__indice_pago_vencido` | T31 | `ix_reserva_en_pago_desde`; la tarea de expiración empieza a liberar `en_pago` |

T28 y T31 no dependen entre sí: la que se integre primero toma la versión menor. La tabla muestra el orden previsto, no una numeración fija: la versión se asigna al integrar cada tarea.

## 8. Prueba en papel

Se recorre el esquema contra un caso incómodo: la aplicación duerme y la tarea de expiración no corre.

1. **9:50** - Ana reserva 2 boletos; su reserva vence a las 10:00.
2. **9:55** - Render suspende la aplicación.
3. **10:20** - Bruno reserva y obtiene esos 2 boletos.
4. **10:21** - Ana consulta su reserva.
5. **10:22** - Ana solicita el pago.

| Paso | Estado de los datos | Resultado |
| --- | --- | --- |
| 3 | La reserva de Ana sigue `activa`, sin boletos; los boletos pasan a `hold` con la reserva de Bruno | Correcto |
| 4 | La reserva de Ana sigue `activa` en la base | **Hallazgo 1** |
| 5 | La actualización condicional (`activa` y dentro de `expira_en`) modifica 0 filas | `409`. Además, los boletos de Ana ya no son suyos, así que la regla de contar filas también lo detendría |

### Hallazgos

1. **El estado que se muestra se calcula al leer.** `GET /reservas/{id}` responde `expirada` si la reserva está `activa` y venció `expira_en`, o `pago_sin_confirmar` si está `en_pago` y pasaron 5 minutos, sin modificar nada. Es el mismo principio de la disponibilidad. Se asigna a T30, que implementa ese endpoint.
2. **La liberación filtra por `reserva_id`.** La tarea de expiración libera los boletos de una reserva con `WHERE reserva_id = ?` y nunca por evento, para no tocar los que otro comprador ya tomó.

### Pendiente para la fase de diseño de la API

- ~~Qué responde `POST /reservas/{id}/pago` si la reserva ya está en `en_pago`~~ **(resuelto):** ver el [diseño de la API](05-api-design.md#solicitar-el-pago-dos-veces-cierra-el-riesgo-2-del-diseño). El esquema lo soporta, pero que la actualización condicional modifique 0 filas **no basta** para decidir, así que hay que releer la reserva.
