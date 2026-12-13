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

## 2. Operaciones

**Criterio.** Para cada operación: ¿es segura (no modifica nada)?, ¿es idempotente (repetirla da el mismo resultado)? y, sobre todo, **¿qué pasa si el cliente la repite sin saber si la primera llegó?** En producción las conexiones se cortan; el cliente reintenta a ciegas.

| Operación | Método y URI | Segura | Idempotente | Éxito |
| --- | --- | --- | --- | --- |
| Crear evento | `POST /eventos` | No | No | `201` |
| Consultar eventos | `GET /eventos` | Sí | Sí | `200` |
| Reservar | `POST /reservas` | No | Sí, por clave natural | `201` la primera vez, `200` en un reintento, con `Location` |
| Consultar reserva | `GET /reservas/{id}` | Sí | Sí | `200` |
| Solicitar pago | `POST /reservas/{id}/pago` | No | Sí, si ya está en `en_pago` | `202` con `Location` hacia la reserva |

Las URIs usan sustantivos en plural y en español, como en el resto del proyecto; la acción la expresa el método HTTP.

### Reintento de `POST /reservas`

**Problema.** El servidor crea la reserva, pero la respuesta `201` se pierde. El cliente reintenta, el índice único parcial ([ADR-0002](adr/0002-indice-unico-parcial-reserva-en-curso.md)) lo rechaza con `409` y el comprador se queda con una reserva cuyo id nunca recibió.

**Decisión.** La pareja (comprador, evento) funciona como **clave natural de idempotencia**. Si el comprador ya tiene una reserva en curso para ese evento:

- **Misma cantidad:** es un reintento. Responde `200` con la reserva existente, el mismo cuerpo y el mismo `Location` que la primera vez. Se usa `200` y no `201` porque no se creó nada nuevo; el cliente debe tratar ambos como éxito.
- **Distinta cantidad:** la intención cambió, ya no es un reintento. Responde `409` e incluye el id de la reserva existente. Devolver la existente haría creer al cliente que su nueva petición se cumplió.

**Orden de las comprobaciones.** La reserva en curso se busca **antes** de tomar boletos. Si fuera después, un reintento cuando quedan menos boletos que `cantidad` (porque la reserva original ya los apartó) recibiría un `409` de "no alcanzan" en lugar de su reserva. Si dos peticiones del mismo comprador compiten, el índice rechaza a la segunda; esa transacción se deshace y repite la búsqueda, que ahora encuentra la reserva ganadora.

**Alternativa descartada.** Un header `Idempotency-Key` enviado por el cliente es la solución estándar y más exacta, pero exige guardar claves, definir su vigencia y manejar su concurrencia. Aquí la clave natural ya existe en el modelo y cubre el caso, con menos piezas.

**Costo.** No distingue un reintento de una segunda petición deliberada con la misma cantidad, pero ambos producen el mismo efecto: el comprador ya tiene esa reserva.

### Reintento de `POST /eventos`

No hay una clave natural (dos eventos pueden compartir nombre y fecha), así que un reintento **crea un segundo evento, con otro id**. Se acepta: es una operación del organizador, poco frecuente y de bajo impacto, y el límite de 1,000 boletos acota el daño. El cuerpo de la respuesta incluye el id, de modo que el organizador puede notar el duplicado, que también aparece en `GET /eventos`.

### `Location` de `POST /eventos`

**Problema.** Las respuestas `201` apuntan con `Location` al recurso creado, pero no existe `GET /eventos/{id}`.

**Decisión.** `POST /eventos` **no devuelve `Location`**: responde `201` con el evento creado en el cuerpo, id incluido. No se agrega `GET /eventos/{id}`, porque el organizador no tiene nada que leer por separado y todo lo que se expone se vuelve contrato (criterio del paso 1).

**Se revisaría si** apareciera un cliente que necesitara consultar un evento individual.

## 3. Contratos

**Criterio.** El contrato de respuesta lo decide lo que el cliente necesita para actuar, no lo que existe en la base de datos. Tres reglas: no se filtran datos internos; cada campo es una promesa que después no se puede retirar sin romper clientes; y los nombres del contrato no tienen por qué ser los de las columnas, para que el esquema pueda cambiar sin que el cliente lo note.

### 3.1 Reserva

Es la respuesta de `POST /reservas` (`201` y `200`) y de `GET /reservas/{id}`.

| Campo | Tipo | Descripción |
| --- | --- | --- |
| `id` | UUID | Identificador de la reserva |
| `eventoId` | UUID | Evento al que pertenece |
| `estado` | texto | `activa`, `en_pago`, `pagada`, `rechazada`, `expirada` o `requiere_reembolso`, calculado al leer |
| `cantidad` | entero | Boletos reservados (de 1 a 3) |
| `importe` | decimal | Total de la reserva en MXN, calculado por el servidor (cantidad × precio); ver [5.1](#51-dinero) |
| `venceEn` | fecha y hora | Plazo vigente; `null` en los estados finales |

```json
{
  "id": "0192f3c4-...",
  "eventoId": "0192f3a1-...",
  "estado": "activa",
  "cantidad": 2,
  "importe": 1500.00,
  "venceEn": "2026-12-12T18:10:00Z"
}
```

**`venceEn` es el plazo vigente.** En `activa` son los 10 minutos del hold; en `en_pago`, los 5 minutos del pago. En ambos estados el cliente se hace la misma pregunta ("¿cuánto tiempo tengo?"), así que un solo campo le da un solo contador. Se calcula al leer, igual que `estado`, sin modificar datos. En `pagada`, `rechazada`, `expirada` y `requiere_reembolso` no hay plazo que contar y vale `null`.

**Se nombró `venceEn` y no `expira_en`** para que el cliente no asuma que siempre son los 10 minutos del hold: el nombre expresa el plazo vigente y no una columna.

**Campos que no se exponen:**

| Campo | Motivo |
| --- | --- |
| `comprador_id` | Redundante: el token ya dice quién consulta y solo el dueño puede ver la reserva |
| `pago_solicitado_en` | Detalle de implementación; al comprador le importa cuándo vence su plazo, no cuándo lo solicitó |
| `clave_idempotencia` | Interna: el cliente no toma decisiones con ella |

**Solo `eventoId`, sin datos del evento.** Copiar el nombre o la descripción obligaría a un `JOIN` en cada consulta y ataría el contrato de la reserva a la forma del evento. El costo es que el cliente debe buscar el evento en `GET /eventos`, y con paginación el evento podría no estar en la primera página. Se revisaría si ese costo se vuelve un problema real para algún cliente.

### 3.2 Evento

**Request de `POST /eventos`.**

| Campo | Tipo | Obligatorio | Validación |
| --- | --- | --- | --- |
| `nombre` | texto | Sí | No vacío (sin contar espacios); máximo 150 |
| `fecha` | fecha y hora | Sí | Posterior al momento actual, según el reloj del servidor |
| `venue` | texto | Sí | No vacío (sin contar espacios); máximo 150 |
| `capacidad` | entero | Sí | De 1 a 1,000 (el máximo es configurable) |
| `precio` | decimal | Sí | En MXN; mayor que 0; máximo 2 decimales; máximo 99,999,999.99 |

```json
{
  "nombre": "Concierto de primavera",
  "fecha": "2027-03-20T20:00:00Z",
  "venue": "Foro Sol",
  "capacidad": 500,
  "precio": 750.00
}
```

**Campos controlados por el servidor.** `id` y `boletosDisponibles` no se aceptan: si el cliente los envía, responde `400` indicando el campo. Se prefiere rechazar a ignorar en silencio, para que el cliente no crea que fijó un valor que se descartó. Spring ignora por defecto las propiedades desconocidas, así que el rechazo debe configurarse de forma explícita.

**Criterio de validación.** Se validan solo las reglas que **protegen al sistema** (no vacío, máximos de la columna, rangos, positivos), nunca las que adivinan lo que el negocio considera válido. Un mínimo de largo para `nombre` o `venue` rechazaría datos legítimos ("Foro Sol" tiene 8 caracteres, "U2" es un nombre válido). El contrato nunca debe aceptar lo que la base de datos va a rechazar, porque eso sería un `500` y no un `400`.

**Regla de la fecha.** Basta con que sea futura (`fecha > ahora`). Como incluye la hora, un evento de hoy a una hora posterior es válido y no hay casos especiales para "hoy".

**Alternativa descartada.** Exigir un mínimo de anticipación (por ejemplo, 3 días) para garantizar un plazo de venta. Es una regla de negocio que el spec no pide, exigiría un valor configurable y complicaría las pruebas. Se revisaría si el negocio necesitara un plazo mínimo de venta.

**Response** de `POST /eventos` (`201`) y de cada elemento de `GET /eventos`.

| Campo | Tipo | Descripción |
| --- | --- | --- |
| `id` | UUID | Identificador del evento |
| `nombre` | texto | |
| `fecha` | fecha y hora | |
| `venue` | texto | |
| `capacidad` | entero | Boletos totales |
| `precio` | decimal | Precio por boleto |
| `boletosDisponibles` | entero | Boletos que se pueden reservar en este momento |

**`boletosDisponibles`** usa la definición única del [diseño de base de datos](04-database-design.md#qué-cuenta-como-boleto-disponible): los boletos `disponible`, los que están en `hold` con la reserva vencida (10 minutos) y los que están en `en_pago` con más de 5 minutos sin respuesta. Mientras no exista el estado `en_pago` (T16 y T17), solo cuentan los dos primeros. Es un dato **informativo** (puede ir atrasado hasta el TTL del cache, 30 s): la reserva decide siempre contra la base de datos.

### 3.3 Qué eventos lista `GET /eventos`

**Decisión.** Lista los eventos cuya `fecha` aún no pasó, **tengan o no boletos disponibles**. Un evento agotado se muestra con `boletosDisponibles: 0`.

**Razonamiento.** Los holds expiran, así que un evento agotado puede volver a tener boletos. Si se ocultara, aparecería y desaparecería sin que el cliente entendiera por qué; mostrarlo con `0` refleja el estado real.

**Alternativa descartada.** Un filtro por parámetro (por ejemplo, incluir pasados o solo con disponibilidad). Es útil, pero queda fuera del alcance del proyecto. Se revisaría si hubiera un cliente que necesitara el histórico.

**Reglas al reservar** (el listado no basta: se valida siempre contra la base de datos):

- El evento no existe: se rechaza.
- El evento ya pasó: se rechaza.
- No hay disponibilidad suficiente: `409` indicando cuántos quedan.

Los códigos exactos de los dos primeros casos se deciden en el paso 4.

**Propagado** el 2026-12-12 a RF-01, RF-02 y RF-03 del spec y a T10, T12 y T13 del backlog.

## 5. Convenciones transversales

### 5.1 Dinero

**Decisión.** Los montos (`precio`, `importe`) viajan como **número decimal con dos decimales** (`750.00`), en pesos mexicanos (**MXN**).

**Razonamiento.** Es el mismo criterio de la base de datos, que descartó los enteros en centavos por el riesgo de olvidar la conversión: exigirle al cliente una conversión (de cadena a número o de centavos a pesos) es una operación que puede olvidarse. Con un número decimal el cliente lee y muestra el valor tal cual. Además, el cliente nunca necesita operar con los montos: el servidor calcula el `importe` (cantidad × precio) y es la fuente de verdad.

**Costo.** Un cliente que interprete el número como `double` (JavaScript) puede perder exactitud si hace aritmética con él. Se mitiga con que el servidor calcula los totales y con que los valores tienen como máximo dos decimales. Queda documentado: los montos son para mostrar, no para calcular.

**Implementación.** En Java los montos son `BigDecimal`. Deben serializarse con exactamente dos decimales y en notación plana (sin `1E+3`), y una entrada con más de dos decimales se rechaza con `400`.

**Moneda.** Siempre MXN. Se documenta en la descripción de la API y de los campos, sin un campo `moneda` en el contrato: agregar un campo después es un cambio compatible, que no rompe a los clientes existentes, así que no se paga hoy por algo que no se necesita. Se revisaría si se agregara otra moneda.

**Alternativas descartadas.** Cadena decimal (obliga al cliente a convertir) y entero en centavos (obliga a convertir en ambos extremos y se lee mal sin contexto).

## Decisiones pendientes

- Orden y paginación de `GET /eventos`, y su efecto sobre la búsqueda del evento de una reserva (paso 5).
- Código de respuesta para un `eventoId` inexistente o de un evento pasado (paso 4).
- Contrato del request de `POST /reservas`.
