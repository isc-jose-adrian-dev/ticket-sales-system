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

- El evento no existe: `422`.
- El evento ya pasó: `409`.
- No hay disponibilidad suficiente: `409` indicando cuántos quedan.

Los motivos de cada código están en la [sección 4](#4-errores).

**Propagado** el 2026-12-12 a RF-01, RF-02 y RF-03 del spec y a T10, T12 y T13 del backlog.

### 3.4 Request de `POST /reservas`

| Campo | Tipo | Obligatorio | Validación |
| --- | --- | --- | --- |
| `eventoId` | UUID | Sí | Con formato de UUID |
| `cantidad` | entero | Sí | De 1 a 3 (sin decimales) |

```json
{
  "eventoId": "0192f3a1-...",
  "cantidad": 2
}
```

El comprador **no** se envía: sale del token. Si el cuerpo trae un campo que no pertenece al contrato, responde `400` indicando el campo, con el mismo criterio que en `POST /eventos`.

## 4. Errores

**Criterio.** El código HTTP responde a "¿qué debe hacer el cliente?", no a "¿dónde falló el servidor?". Y el cuerpo del error debe permitirle corregir su petición **sin leer el código del servidor**.

### 4.1 Códigos de estado

| Código | Significa | Qué hace el cliente |
| --- | --- | --- |
| `400` | La petición está mal construida: JSON ilegible, campo faltante o desconocido, tipo equivocado (`"dos"`, `2.5`), valor fuera de rango, UUID mal formado | Corregir la petición y reenviarla |
| `401` | Sin token válido, o token vencido | Autenticarse de nuevo |
| `403` | Token válido, pero sin el rol requerido | No puede; es otro tipo de usuario |
| `404` | La reserva de la URL no existe **o es ajena** (la misma respuesta en ambos casos, [ADR-0005](adr/0005-404-en-recursos-ajenos.md)) | Revisar el id |
| `409` | La petición es válida, pero el estado actual lo impide | Depende del código; ver abajo |
| `422` | La petición está bien formada, pero apunta a algo que no existe | Elegir un recurso que exista |
| `429` | Se superó el límite de peticiones; trae la cabecera `Retry-After` | Esperar ese tiempo |
| `500` | Fallo interno | Reintentar más tarde; el error no es suyo |

**`409` y `422` no se confunden.** `409` es para cuando la petición sería correcta en otro momento o con otro estado (agotado, evento pasado, reserva expirada). `422` es para cuando la referencia nunca podría cumplirse tal como se envió. El criterio práctico: ¿cambiaría la respuesta si el cliente reintentara más tarde? Un evento agotado puede volver a tener boletos; un evento inexistente no aparece solo.

### 4.2 Formato del cuerpo

Todo error usa el formato **Problem Details** ([RFC 9457](https://www.rfc-editor.org/rfc/rfc9457), `application/problem+json`), que Spring Boot soporta de forma nativa. Así los clientes tienen una sola forma de leer cualquier error.

| Campo | Descripción |
| --- | --- |
| `status` | El código HTTP |
| `title` | Frase estándar del código (por ejemplo, `Conflict`) |
| `detail` | Frase en español para una persona. **No es para que el código la compare** |
| `codigo` | Identificador estable del error (ver el catálogo). **El cliente decide con él**, no con `detail` |
| `errores` | Solo en `400`: lista de `{ campo, mensaje }`, **con todos** los errores encontrados |
| campos extra | Datos que el cliente necesita para actuar (ver el catálogo) |

```json
{
  "status": 400,
  "title": "Bad Request",
  "codigo": "validacion",
  "detail": "La petición tiene 2 errores de validación.",
  "errores": [
    { "campo": "eventoId", "mensaje": "debe ser un UUID válido" },
    { "campo": "cantidad", "mensaje": "debe estar entre 1 y 3" }
  ]
}
```

```json
{
  "status": 409,
  "title": "Conflict",
  "codigo": "boletos_insuficientes",
  "detail": "Solo quedan 2 boletos disponibles.",
  "disponibles": 2
}
```

### 4.3 Catálogo

| Código HTTP | `codigo` | Cuándo | Campos extra |
| --- | --- | --- | --- |
| `400` | `validacion` | Cuerpo o parámetros inválidos (también un id de ruta que no es UUID) | `errores` |
| `401` | `no_autenticado` | Sin token válido | — |
| `403` | `sin_permiso` | Falta el rol requerido | — |
| `404` | `reserva_no_encontrada` | La reserva no existe o es ajena | — |
| `409` | `boletos_insuficientes` | No alcanzan los boletos pedidos | `disponibles` |
| `409` | `reserva_en_curso` | Ya hay una reserva en curso para el evento con otra cantidad | `reservaId` |
| `409` | `evento_pasado` | El evento ya pasó | — |
| `409` | `reserva_no_pagable` | La reserva ya expiró o terminó (`pagada`, `rechazada`, `expirada`, `requiere_reembolso`) | — |
| `422` | `evento_no_encontrado` | El `eventoId` no corresponde a ningún evento | — |
| `429` | `limite_excedido` | Se superó el límite de peticiones | Cabecera `Retry-After` |
| `500` | `error_interno` | Fallo no previsto | — |

### 4.4 Orden de las comprobaciones

```
401 sin token  ->  429 límite  ->  403 rol  ->  400 forma (TODOS los errores)  ->  422 / 409 estado (de uno en uno)
```

Se rechaza primero lo barato, antes de tocar la base de datos. Los errores `422` y `409` solo pueden evaluarse cuando la forma es válida (no se puede buscar un evento con un `eventoId` que no es UUID), por eso aparecen de uno en uno.

### 4.5 Decisiones

- **Todos los errores de validación en una sola respuesta.** Cada reenvío que se ahorra el cliente es una ida y vuelta menos. El costo es mínimo: la validación ya recolecta todas las violaciones.
- **El cliente decide con `codigo`, nunca con `detail`.** El texto puede mejorarse o traducirse sin romper a nadie; el código es parte del contrato.
- **Sin detalles internos.** El cuerpo nunca incluye trazas, nombres de restricciones (`uq_reserva_en_curso`) ni consultas. Un `500` solo dice que falló algo interno; el detalle va al log.
- **Un `404` idéntico para la reserva inexistente y la ajena**, para no revelar qué ids existen.
- **`type` se deja en `about:blank`**, el valor por defecto de la RFC, y la identificación del error la lleva `codigo`. Un `type` con una URL de documentación obligaría a mantener páginas por cada error. Se revisaría si la API tuviera una documentación pública por tipo de error.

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
- Versionado, formato de fechas y encabezados (resto del paso 5).
