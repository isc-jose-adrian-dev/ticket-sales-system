# Diseño de la API - Sistema de Reservas y Venta de Boletos

*Fecha: 2026-12-12 · Última actualización: 2026-12-22 · Estado: diseñado, sin implementar*

Este documento define el **contrato** de la API antes de implementarla (design-first). Parte de la tabla de endpoints del [diseño del sistema](03-system-design.md#4-interfaz-de-la-api), la detalla y cierra sus preguntas abiertas. Los requisitos están en la [especificación](01-spec.md) y el modelo de datos en el [diseño de base de datos](04-database-design.md). El contrato ejecutable, que es la fuente de verdad, está en [`openapi.yaml`](openapi.yaml).

**Convención de rutas.** Todas cuelgan de `/v1`. En este documento y en los demás se escriben sin el prefijo: `POST /eventos` es `POST /v1/eventos`. Ver [5.2](#52-versionado).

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

*La clave de idempotencia del pago está en el [ADR-0010](adr/0010-clave-de-idempotencia-del-pago.md).*

Si `POST /reservas/{id}/pago` se recibe cuando la reserva **ya está en `en_pago` y dentro de sus 5 minutos**, responde `202 Accepted` con el mismo `Location`, sin crear ni cambiar nada. La operación es idempotente. Con los 5 minutos vencidos se trata como `pago_sin_confirmar` (`409`), aunque la tarea de expiración no haya corrido.

**Razonamiento.** El cliente no puede saber si su primera petición llegó (una conexión cortada, un doble clic). Con una respuesta idempotente el reintento siempre es seguro y no exige lógica especial. Un `409` obligaría al cliente a interpretar como "todo va bien" lo que parece un error.

**Frontera.** Si la reserva está `pago_sin_confirmar`, `pagada`, `rechazada`, `expirada` o `requiere_reembolso`, la solicitud ya no tiene sentido y responde `409`.

**Implementación.** La transición `activa` a `en_pago` es una actualización condicional ([ADR-0008](adr/0008-actualizaciones-condicionales-con-plazo.md)), y que modifique 0 filas no distingue un reintento (`202`) de una reserva expirada o terminada (`409`): hay que releer la reserva para decidir, con el estado calculado según el plazo y no solo con el guardado. Es lo que ocurre con un doble clic, cuando la segunda petición espera el bloqueo de la primera y luego no encuentra nada que modificar.

## 2. Operaciones

**Criterio.** Para cada operación: ¿es segura (no modifica nada)?, ¿es idempotente (repetirla da el mismo resultado)? y, sobre todo, **¿qué pasa si el cliente la repite sin saber si la primera llegó?** En producción las conexiones se cortan; el cliente reintenta a ciegas.

| Operación | Método y URI | Segura | Idempotente | Éxito |
| --- | --- | --- | --- | --- |
| Crear evento | `POST /eventos` | No | No | `201` con `Location` hacia el evento |
| Consultar eventos | `GET /eventos` | Sí | Sí | `200`, una página a la vez |
| Consultar un evento | `GET /eventos/{id}` | Sí | Sí | `200` |
| Reservar | `POST /reservas` | No | Sí, por clave natural | `201` la primera vez, `200` en un reintento, con `Location` |
| Consultar reserva | `GET /reservas/{id}` | Sí | Sí | `200` |
| Solicitar pago | `POST /reservas/{id}/pago` | No | Sí, si está en `en_pago` y dentro de su plazo | `202` con `Location` hacia la reserva |

Las URIs usan sustantivos en plural y en español, como en el resto del proyecto; la acción la expresa el método HTTP.

### Reintento de `POST /reservas`

*Decisión registrada en el [ADR-0013](adr/0013-reintento-de-reserva-con-clave-natural.md).*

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

**Problema.** Las respuestas `201` apuntan con `Location` al recurso creado, y el primer diseño no incluía `GET /eventos/{id}`.

**Decisión.** `POST /eventos` responde `201` con el evento creado en el cuerpo, id incluido, y `Location` hacia `/eventos/{id}`.

**Historia de la decisión.** Primero se descartó el endpoint y se quitó el `Location`, porque el organizador no tenía nada que leer por separado, y se dejó escrito que se revisaría si apareciera un cliente que necesitara consultar un evento individual. Ese cliente apareció al decidir la paginación: con un listado por cursor no se puede buscar un evento por id, y el comprador que consulta su reserva necesita saber de qué evento es. La decisión se revisó porque su supuesto dejó de ser cierto.

## 3. Contratos

**Criterio.** El contrato de respuesta lo decide lo que el cliente necesita para actuar, no lo que existe en la base de datos. Tres reglas: no se filtran datos internos; cada campo es una promesa que después no se puede retirar sin romper clientes; y los nombres del contrato no tienen por qué ser los de las columnas, para que el esquema pueda cambiar sin que el cliente lo note.

### 3.1 Reserva

Es la respuesta de `POST /reservas` (`201` y `200`) y de `GET /reservas/{id}`.

| Campo | Tipo | Descripción |
| --- | --- | --- |
| `id` | UUID | Identificador de la reserva |
| `eventoId` | UUID | Evento al que pertenece |
| `estado` | texto | `activa`, `en_pago`, `pago_sin_confirmar`, `pagada`, `rechazada`, `expirada` o `requiere_reembolso`, calculado al leer; ver los estados más abajo |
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

**`venceEn` es el plazo vigente.** En `activa` son los 10 minutos del hold; en `en_pago`, los 5 minutos del pago. En ambos estados el cliente se hace la misma pregunta ("¿cuánto tiempo tengo?"), así que un solo campo le da un solo contador. Se calcula al leer, igual que `estado`, sin modificar datos. En `pago_sin_confirmar` tampoco hay plazo, porque se espera la respuesta del proveedor, ni en los estados finales (`pagada`, `rechazada`, `expirada` y `requiere_reembolso`): vale `null`.

**Se nombró `venceEn` y no `expira_en`** para que el cliente no asuma que siempre son los 10 minutos del hold: el nombre expresa el plazo vigente y no una columna.

**Estados.** Un estado es **final** si ya no cambiará; el cliente consulta hasta llegar a uno. La finalidad está en el dato, no en la documentación ([ADR-0017](adr/0017-estado-pago-sin-confirmar.md)).

| Estado | Significado | ¿Final? | `venceEn` |
| --- | --- | --- | --- |
| `activa` | Boletos apartados; el comprador puede solicitar el pago hasta `venceEn` | No | 10 minutos |
| `en_pago` | Pago solicitado y en proceso | No | 5 minutos |
| `pago_sin_confirmar` | Se solicitó el pago y el proveedor no respondió en 5 minutos. Los boletos ya se liberaron. Si el proveedor confirma un cobro pasa a `requiere_reembolso`; si no hubo cobro, a `expirada` | No | `null` |
| `pagada` | Cobro exitoso dentro del plazo; los boletos son del comprador | Sí | `null` |
| `rechazada` | El proveedor rechazó el pago; no se cobró y los boletos se liberaron | Sí | `null` |
| `expirada` | El plazo venció sin que hubiera un cobro | Sí | `null` |
| `requiere_reembolso` | Se cobró, pero fuera de plazo y la venta no se concretó; los boletos se liberaron. El reembolso queda fuera del alcance del sistema: solo se registra | Sí | `null` |

```mermaid
stateDiagram-v2
    [*] --> activa
    activa --> en_pago: solicita el pago a tiempo
    activa --> expirada: 10 min sin solicitar el pago
    en_pago --> pagada: cobro exitoso
    en_pago --> rechazada: pago rechazado
    en_pago --> requiere_reembolso: éxito fuera de plazo
    en_pago --> pago_sin_confirmar: 5 min sin respuesta
    pago_sin_confirmar --> requiere_reembolso: el proveedor confirma el cobro
    pago_sin_confirmar --> expirada: no hubo cobro
```

**Campos que no se exponen:**

| Campo | Motivo |
| --- | --- |
| `comprador_id` | Redundante: el token ya dice quién consulta y solo el dueño puede ver la reserva |
| `pago_solicitado_en` | Detalle de implementación; al comprador le importa cuándo vence su plazo, no cuándo lo solicitó |
| `clave_idempotencia` | Interna: el cliente no toma decisiones con ella |

**Solo `eventoId`, sin datos del evento.** Copiar el nombre o la descripción obligaría a un `JOIN` en cada consulta y ataría el contrato de la reserva a la forma del evento. El cliente obtiene el evento con `GET /eventos/{id}` (ver [3.3](#33-consulta-de-eventos)), que existe justamente para esto.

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

**Response** de `POST /eventos` (`201`), de `GET /eventos/{id}` y de cada elemento de `GET /eventos`.

| Campo | Tipo | Descripción |
| --- | --- | --- |
| `id` | UUID | Identificador del evento |
| `nombre` | texto | |
| `fecha` | fecha y hora | |
| `venue` | texto | |
| `capacidad` | entero | Boletos totales |
| `precio` | decimal | Precio por boleto |
| `boletosDisponibles` | entero | Boletos que se pueden reservar en este momento |

**`boletosDisponibles`** usa la definición única del [diseño de base de datos](04-database-design.md#qué-cuenta-como-boleto-disponible): los boletos `disponible`, los que están en `hold` con la reserva vencida (10 minutos) y los que están en `en_pago` con más de 5 minutos sin respuesta. Mientras no exista el estado `en_pago` (T16 y T31), solo cuentan los dos primeros. Es un dato **informativo** (puede ir atrasado hasta el TTL del cache, 30 s): la reserva decide siempre contra la base de datos.

### 3.3 Consulta de eventos

**Decisión.** Lista los eventos cuya `fecha` aún no pasó, **tengan o no boletos disponibles**. Un evento agotado se muestra con `boletosDisponibles: 0`.

**Razonamiento.** Los holds expiran, así que un evento agotado puede volver a tener boletos. Si se ocultara, aparecería y desaparecería sin que el cliente entendiera por qué; mostrarlo con `0` refleja el estado real.

**Alternativa descartada.** Un filtro por parámetro (por ejemplo, incluir pasados o solo con disponibilidad). Es útil, pero queda fuera del alcance del proyecto. Se revisaría si hubiera un cliente que necesitara el histórico.

**`GET /eventos/{id}`.** Devuelve un evento con el mismo contrato, **también si ya pasó**: el comprador debe poder ver de qué evento es una reserva antigua. Es público, como el listado. Un id que no existe responde `404` con `codigo: evento_no_encontrado`, y uno que no es un UUID, `400`. No usa cache por ahora (es una consulta por clave primaria); se revisaría si una medición lo pidiera.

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

### 3.5 Paginación del listado

*Decisión registrada en el [ADR-0014](adr/0014-paginacion-por-cursor-y-consulta-de-evento.md).*

**Decisión.** `GET /eventos` se pagina **por cursor** y se ordena por `fecha` ascendente, con `id` como desempate.

| Parámetro | Descripción |
| --- | --- |
| `limite` | Eventos por página, de 1 a 50; 20 por defecto (ambos valores son configurables) |
| `despues` | Cursor opaco que devolvió la página anterior; sin él se pide la primera página |

```json
{
  "datos": [ { "id": "0192f3a1-...", "nombre": "Concierto de primavera", "...": "..." } ],
  "siguiente": "eyJmZWNoYSI6Ij..."
}
```

`siguiente` vale `null` en la última página.

**Razonamiento del orden.** El comprador quiere ver primero lo más próximo. Ordenar por `id` sería ordenar por cuándo se creó el evento, que no le dice nada. El `id` solo desempata, porque dos eventos pueden compartir fecha, y al ser un UUID versión 7 (ordenable por tiempo) el desempate es estable.

**Razonamiento del cursor.** El listado solo muestra eventos con `fecha > ahora`, así que el conjunto cambia con el paso del tiempo: cada evento sale al llegar su hora. Con paginación por desplazamiento (`pagina=2`) eso mueve las posiciones y el cliente vería duplicados u omisiones. Con un cursor el servidor continúa después del último evento que el cliente vio, y no le afecta. La consulta compara `(fecha, id)` contra el cursor.

**Reglas.**

- El cursor es **opaco**: el cliente no debe interpretarlo. Es el `(fecha, id)` del último evento visto codificado en Base64, de modo que su contenido puede cambiar sin romper a nadie. Un cursor alterado responde `400` (`campo: despues`).
- Un `limite` fuera de rango responde `400`; no se ajusta en silencio, con el mismo criterio que los campos desconocidos.
- Para saber si hay otra página se piden `limite + 1` filas y se descarta la sobrante.
- La consulta necesita el índice `evento (fecha, id)` ([diseño de base de datos](04-database-design.md#5-índices)).
- El cache guarda una entrada por cursor y límite. Para invalidarlas tras un cambio, la clave lleva un número de versión que se incrementa, en lugar de borrar cada entrada (T19).

**Costo.** No se puede saltar a una página concreta ni se conoce el total, y hay que escribir la consulta, el cursor y el índice.

**Alternativa descartada.** Paginación por desplazamiento (`pagina` y `tamano`): es más simple y permite saltar de página, pero se desordena cuando el conjunto cambia mientras el cliente navega. Se revisaría si hubiera una interfaz que necesitara ir a una página concreta.

## 4. Errores

*Decisión registrada en el [ADR-0015](adr/0015-errores-con-problem-details.md).*

**Criterio.** El código HTTP responde a "¿qué debe hacer el cliente?", no a "¿dónde falló el servidor?". Y el cuerpo del error debe permitirle corregir su petición **sin leer el código del servidor**.

### 4.1 Códigos de estado

| Código | Significa | Qué hace el cliente |
| --- | --- | --- |
| `400` | La petición está mal construida: JSON ilegible, campo faltante o desconocido, tipo equivocado (`"dos"`, `2.5`), valor fuera de rango, UUID mal formado, cursor o límite de página inválidos | Corregir la petición y reenviarla |
| `401` | Sin token válido, o token vencido | Autenticarse de nuevo |
| `403` | Token válido, pero sin el rol requerido | No puede; es otro tipo de usuario |
| `404` | La reserva o el evento de la URL no existe. En la reserva, también si es **ajena**, con la misma respuesta en ambos casos ([ADR-0005](adr/0005-404-en-recursos-ajenos.md)) | Revisar el id |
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
| `404` | `evento_no_encontrado` | El evento de la URL no existe (`GET /eventos/{id}`) | — |
| `409` | `boletos_insuficientes` | No alcanzan los boletos pedidos | `disponibles` |
| `409` | `reserva_en_curso` | Ya hay una reserva en curso para el evento con otra cantidad | `reservaId` |
| `409` | `evento_pasado` | El evento ya pasó | — |
| `409` | `reserva_no_pagable` | La reserva ya expiró o terminó (`pago_sin_confirmar`, `pagada`, `rechazada`, `expirada`, `requiere_reembolso`) | — |
| `422` | `evento_no_encontrado` | El `eventoId` del cuerpo de `POST /reservas` no corresponde a ningún evento | — |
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
- **`evento_no_encontrado` con `404` o con `422`.** Es el mismo `codigo`: lo que falta es el mismo evento. El código HTTP indica dónde estaba la referencia: en la URL (`404`, el recurso que se pidió no existe) o en el cuerpo (`422`, la petición apunta a algo que no existe).
- **`type` se deja en `about:blank`**, el valor por defecto de la RFC, y la identificación del error la lleva `codigo`. Un `type` con una URL de documentación obligaría a mantener páginas por cada error. Se revisaría si la API tuviera una documentación pública por tipo de error.

## 5. Convenciones transversales

### 5.1 Dinero

*Decisión registrada en el [ADR-0016](adr/0016-dinero-como-numero-decimal.md).*

**Decisión.** Los montos (`precio`, `importe`) viajan como **número decimal con dos decimales** (`750.00`), en pesos mexicanos (**MXN**).

**Razonamiento.** Es el mismo criterio de la base de datos, que descartó los enteros en centavos por el riesgo de olvidar la conversión: exigirle al cliente una conversión (de cadena a número o de centavos a pesos) es una operación que puede olvidarse. Con un número decimal el cliente lee y muestra el valor tal cual. Además, el cliente nunca necesita operar con los montos: el servidor calcula el `importe` (cantidad × precio) y es la fuente de verdad.

**Costo.** Un cliente que interprete el número como `double` (JavaScript) puede perder exactitud si hace aritmética con él. Se mitiga con que el servidor calcula los totales y con que los valores tienen como máximo dos decimales. Queda documentado: los montos son para mostrar, no para calcular.

**Implementación.** En Java los montos son `BigDecimal`. Deben serializarse con exactamente dos decimales y en notación plana (sin `1E+3`), y una entrada con más de dos decimales se rechaza con `400`.

**Moneda.** Siempre MXN. Se documenta en la descripción de la API y de los campos, sin un campo `moneda` en el contrato: agregar un campo después es un cambio compatible, que no rompe a los clientes existentes, así que no se paga hoy por algo que no se necesita. Se revisaría si se agregara otra moneda.

**Alternativas descartadas.** Cadena decimal (obliga al cliente a convertir) y entero en centavos (obliga a convertir en ambos extremos y se lee mal sin contexto).

### 5.2 Versionado

**Decisión.** Todas las rutas cuelgan de `/v1`, y los `Location` incluyen el prefijo. La documentación interactiva (Swagger UI) y las rutas operativas (salud) quedan fuera de él.

**Razonamiento.** Es barato ahora y caro después: hoy es un prefijo; cuando ya haya clientes usando `/eventos`, agregarlo obliga a mantener las rutas viejas o a romperlas.

**Dónde va.** En la URL y no en una cabecera (`Accept`). La versión en la URL es visible en Swagger y en los logs, se prueba desde un navegador y se enruta o se cachea sin interpretar cabeceras. La versión en cabecera es más pura, pero invisible.

**Qué obliga a una `v2`.**

| No rompe a los clientes (sigue en `v1`) | Rompe a los clientes (exige `v2`) |
| --- | --- |
| Agregar un endpoint | Quitar o renombrar un campo |
| Agregar un campo opcional a una respuesta | Cambiar el tipo o el significado de un campo |
| Agregar un campo opcional a una petición | Hacer obligatorio un campo de la petición |
| Agregar un `codigo` de error | Cambiar el código HTTP de una condición |

**Contrato con los clientes.** Deben ignorar los campos que no conozcan y tratar un `estado` o un `codigo` desconocido como un error genérico de su clase. Sin esa regla, agregar un valor sería también un cambio que rompe.

**Costo.** Cada ruta, cada `Location` y cada regla de seguridad o de límite de peticiones lleva el prefijo. No se prepara una `v2`: solo se paga el prefijo.

### 5.3 Fechas, nombres y formato

**Fechas.** Son instantes en ISO 8601 (`2026-12-12T18:10:00Z`). Las respuestas van **siempre en UTC**, con `Z`. Las peticiones aceptan cualquier desfase (`2027-03-20T20:00:00-06:00`), que el servidor convierte a UTC; una fecha **sin zona horaria** responde `400`, porque no dice de dónde es la hora. Es el mismo criterio de la base de datos (`TIMESTAMPTZ`, `Instant`): un instante no depende de una zona, y la zona es asunto de presentación del cliente. Hay que probar que se acepta con desfase y se rechaza sin zona.

**Nombres.**

- Campos JSON en `camelCase` (`eventoId`, `boletosDisponibles`).
- Rutas en minúsculas, con sustantivos en plural y en español.
- Valores de `estado` y de `codigo` en minúsculas con guion bajo (`en_pago`, `boletos_insuficientes`): son identificadores del dominio, no campos.

**Formato.** JSON en UTF-8 (`application/json`) y, para los errores, `application/problem+json`.

## 6. Seguridad en el contrato

**Criterio.** Los pasos 4 y 5 dijeron cómo se responde; este dice **quién puede llamar qué** y **qué se revela** cuando no puede. Casi todo estaba decidido por separado (diseño del sistema, ADR-0005, catálogo de errores); aquí se junta en una matriz para buscar los huecos, que es donde aparecen los fallos de seguridad.

### 6.1 Matriz de acceso

| Operación | Sin token | `buyer` | `organizer` |
| --- | --- | --- | --- |
| `GET /eventos` y `GET /eventos/{id}` | Permitido | Permitido | Permitido |
| `POST /eventos` | `401` | `403` | Permitido |
| `POST /reservas` | `401` | Permitido | `403` |
| `GET /reservas/{id}` | `401` | Permitido, solo dueño (`404` si es ajena) | `403` |
| `POST /reservas/{id}/pago` | `401` | Permitido, solo dueño (`404` si es ajena) | `403` |

### 6.2 Decisiones

- **Un rol es un permiso sobre operaciones, no un rango.** Cada operación exige un rol y un token pasa si lo trae. Los roles no son una jerarquía: el `organizer` no es un "super comprador" ni al revés.
- **Un `organizer` recibe `403` en los endpoints de compra**, incluso sobre su propio evento. Que un organizador reserve o compre boletos queda fuera del alcance.
- **Un token con ambos roles puede hacer lo que permita cualquiera de los dos.** Una regla de "prevalece el de mayor peso" sirve para resolver conflictos entre reglas que se contradicen (una permite y otra niega), y aquí no hay reglas que nieguen. Además, con una jerarquía en la que el `organizer` prevaleciera, un usuario con ambos roles nunca podría reservar. **Costo aceptado:** ese usuario podría reservar boletos de su propio evento. La demo no crea usuarios con los dos roles.
- **El rol se comprueba antes de buscar el recurso.** Un `organizer` que llama a `GET /reservas/{id}` recibe `403`, no `404`: el rol habla de quién llama, no del recurso.
- **`401` lleva la cabecera `WWW-Authenticate: Bearer`** ([RFC 6750](https://www.rfc-editor.org/rfc/rfc6750)) y el `codigo` `no_autenticado`. Cubre el token ausente, vencido o alterado. `403` usa `sin_permiso`. Ambos cuerpos siguen el formato de la [sección 4](#4-errores); Spring Security los devuelve vacíos por defecto, así que hay que personalizarlos.
- **Una reserva ajena responde `404`** igual que una inexistente ([ADR-0005](adr/0005-404-en-recursos-ajenos.md)) y se registra en los logs con el `sub` del token y el id consultado.
- **La identidad sale del `sub` del token**, nunca del cuerpo.
- **En un endpoint público, un token inválido se ignora.** "Público" no debe depender de un token: si uno vencido hiciera fallar `GET /eventos`, Swagger UI fallaría con la sesión expirada en un endpoint que no la necesita. Spring Security rechaza por defecto los tokens inválidos incluso en rutas públicas, así que hay que configurarlo y probarlo.
- **Los roles se leen de los roles de realm del token** (`realm_access.roles` en Keycloak). Se verifica al configurar Keycloak (T06).

**Limitación aceptada.** No hay autorización por atributos más allá del dueño de la reserva: cualquier `organizer` puede crear eventos, y no hay operaciones para modificarlos o borrarlos.

## 7. Contrato ejecutable

### 7.1 `openapi.yaml`

**Decisión.** *Contract-first*. El contrato se escribe a mano en [`openapi.yaml`](openapi.yaml) (OpenAPI 3.1) **antes** que el código y es la fuente de verdad: el código lo cumple, no lo define. Cubre las 6 operaciones, sus esquemas, los errores con un ejemplo cada uno, las cabeceras (`Location`, `Retry-After`, `WWW-Authenticate`) y la seguridad. Cada operación indica en su descripción el rol que exige.

**Razonamiento.** Este documento es lo que se defiende ante un entrevistador. Si el contrato se generara desde el código, el código decidiría el contrato y el diseño quedaría como un comentario. Además, con *contract-first* el artefacto existe desde hoy, antes de la primera línea de código; con *code-first* solo aparecería cuando los controladores estén escritos.

**Costo.** Hay dos descripciones del mismo contrato (la escrita y la que el código implica) que pueden divergir en silencio si nadie las compara. Para eso sirve el punto siguiente.

### 7.2 Cómo se evita que el código se desvíe

Dos mecanismos que se complementan: el primero cubre lo que el código **declara**; el segundo, lo que **hace**.

| Mecanismo | Qué detecta | Cuándo |
| --- | --- | --- |
| **Desvío de estructura** | Se genera el OpenAPI desde el código (springdoc) y se compara contra `docs/openapi.yaml`. La comparación debe ser **semántica** (una herramienta como `oasdiff`), no textual: el orden o las descripciones no deben fallar el build; sí los cambios que rompen a un cliente (ruta, campo, tipo, obligatoriedad, códigos de respuesta) | En el build y en el CI (T22 y T25) |
| **Cumplimiento del comportamiento** | Cada prueba de integración valida que la respuesta real cumple el esquema del contrato: un `200` donde el contrato dice `201`, o un error sin `codigo` | En las pruebas de cada endpoint |

### 7.3 Qué cambia en el backlog

T22 deja de ser "documentar lo ya construido": Swagger UI **sirve** el contrato escrito, y la tarea agrega la comprobación de desvío. Las pruebas de integración de cada endpoint validan sus respuestas contra el esquema.

### 7.4 Limitaciones

- La versión de springdoc debe generar OpenAPI 3.1 para que la comparación sea directa; se verifica en T22.
- `bearerAuth` obliga a pegar el token en Swagger UI. Un flujo OAuth2 con Keycloak es más cómodo para la demo, pero exige configurar el cliente y los orígenes permitidos en Keycloak (T06 y T26).

### 7.5 Prueba en papel

Se recorrió un caso incómodo contra `openapi.yaml`: la aplicación recibe un doble clic al pagar y el proveedor responde tarde.

| Hora | Petición | Respuesta | `estado` después | `venceEn` |
| --- | --- | --- | --- | --- |
| 10:00:00 | `POST /reservas` | `201` | `activa` | 10:10:00 |
| 10:09:50 (1.ª) | `POST /reservas/{id}/pago` | `202` | `en_pago` | 10:14:50 |
| 10:09:50 (2.ª) | `POST /reservas/{id}/pago` | `202` | `en_pago` | 10:14:50 |
| 10:12:00 | `GET /reservas/{id}` | `200` | `en_pago` | 10:14:50 |
| 10:14:50 a 10:15:30 | `GET /reservas/{id}` | `200` | `pago_sin_confirmar` | `null` |
| 10:16:00 | `GET /reservas/{id}` | `200` | `requiere_reembolso` | `null` |

En la segunda petición de las 10:09:50, la actualización espera el bloqueo de la primera y luego no modifica filas; se relee la reserva y se responde `202`.

**Hallazgos.**

1. **Modificar 0 filas no distingue un reintento de una reserva expirada.** El diseño de base de datos y el ADR-0008 decían que 0 filas significaba rechazar el pago, lo que contradecía el `202` idempotente. Se corrigieron (ver [Solicitar el pago dos veces](#solicitar-el-pago-dos-veces-cierra-el-riesgo-2-del-diseño)).
2. **`expirada` no siempre era final.** Entre las 10:14:50 y las 10:15:30 la reserva se mostraba `expirada` y luego pasaba a `requiere_reembolso`; un cliente que consulta hasta un estado final se detenía ahí y nunca se enteraba del cobro. Se resolvió con un estado visible y guardado, `pago_sin_confirmar` ([ADR-0017](adr/0017-estado-pago-sin-confirmar.md)).
3. **El contrato no explicaba los estados.** No decía qué significa `requiere_reembolso`, cuáles son finales ni qué transiciones existen. Se agregó la tabla de estados y su diagrama en la sección 3.1, y las descripciones en `openapi.yaml`.

## Decisiones pendientes

- Declarar `info.license` en `openapi.yaml` si el repositorio adopta una licencia (es la única advertencia del linter).
- Cómo inicia sesión Swagger UI: token pegado a mano (`bearerAuth`, como está hoy) o flujo OAuth2 con Keycloak (T22).
