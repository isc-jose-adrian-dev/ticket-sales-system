# Diseño del sistema - Sistema de Reservas y Venta de Boletos

*Fecha: 2026-12-09 · Última actualización: 2026-12-22 · Estado: diseñado, sin implementar*

## 1. Contexto y objetivos

Este documento describe **cómo** está diseñado el sistema y **por qué**. Lo que el sistema debe hacer (actores, alcance, requisitos y criterios de aceptación) está en la [especificación técnica](01-spec.md); el orden de construcción, en el [backlog](02-backlog-tasks.md). Las decisiones más difíciles de revertir tienen su propio [ADR](#9-índice-de-adrs).

El diseño busca, en este orden:

1. **No sobrevender** boletos ni cobrar dos veces.
2. Que la consulta de disponibilidad sea rápida bajo carga.
3. Funcionar con **costo cero** en servicios gratuitos, con una demo que cualquiera pueda probar.

## 2. Arquitectura

```mermaid
flowchart TD
    Cliente["Cliente (Swagger UI)"] -->|login| KC["Keycloak<br/>Cloud-IAM"]
    Cliente --> API["API Spring Boot<br/>(monolito modular)"]
    API --> PG[("PostgreSQL<br/>Neon")]
    API --> Redis[("Redis<br/>Upstash")]
    Pub["Publicador del outbox"] --> PG
    Pub --> MQ[("RabbitMQ<br/>CloudAMQP")]
    MQ --> Cons["Consumidor de pagos"]
    Cons --> PG
    Cons --> Prov["Proveedor de pagos<br/>(simulado)"]
    Exp["Tarea de expiración"] --> PG
```

| Componente | Responsabilidad |
| --- | --- |
| API | Valida el token, aplica el límite de peticiones y atiende los endpoints |
| PostgreSQL | **Fuente de verdad**: eventos, boletos, reservas y mensajes pendientes |
| Redis | Cache de la consulta de disponibilidad |
| Publicador del outbox | Envía a RabbitMQ los mensajes pendientes guardados en PostgreSQL |
| RabbitMQ | Entrega los mensajes de "pago solicitado" |
| Consumidor de pagos | Llama al proveedor, registra el resultado y marca la venta |
| Tarea de expiración | Pone al día los estados de las reservas vencidas |
| Keycloak | Emite los tokens y define los roles |

Es un **monolito modular**: el publicador, el consumidor y la tarea de expiración forman parte de la misma aplicación y se muestran aparte porque se ejecutan por su cuenta. Un monolito permite demostrar concurrencia y mensajería sin el costo operativo de varios servicios.

**Autenticación y demo.** La API valida la firma de los tokens con la clave pública de Keycloak, sin consultarlo en cada petición. Keycloak corre en Docker en local y en Cloud-IAM (plan Freemium) en la nube. Ese plan no incluye respaldos ni exportación del realm, así que la configuración usada en local se guarda en el repositorio. La demo publica varios compradores y un organizador, sin permisos de administración. Render gratuito suspende el servicio tras 15 minutos sin tráfico y tarda cerca de un minuto en despertar.

## 3. Modelo de datos y estados

| Entidad | Atributos clave | Relación |
| --- | --- | --- |
| Evento | id, nombre, fecha, venue, capacidad, precio | Tiene muchos boletos |
| Boleto | id, evento_id, reserva_id, estado (`disponible` / `hold` / `en_pago` / `vendido`) | Pertenece a un evento y, si está apartado o vendido, a una reserva. Sin número de butaca (admisión general) |
| Reserva | id, comprador_id, evento_id, estado, cantidad, importe, expira_en, pago_solicitado_en, clave_idempotencia | Aparta uno o más boletos de **un mismo evento**; comparten plazo y pago |
| Mensaje outbox | id, reserva_id, contenido, publicado_en | Se guarda en la misma transacción que el cambio a `en_pago` |

Estados de la reserva: `activa`, `en_pago`, `pago_sin_confirmar`, `pagada`, `rechazada`, `expirada`, `requiere_reembolso`. Los finales son `pagada`, `rechazada`, `expirada` y `requiere_reembolso`; `pago_sin_confirmar` (el proveedor no respondió en 5 minutos) **no es final** y se resuelve a `requiere_reembolso` o a `expirada` ([ADR-0017](adr/0017-estado-pago-sin-confirmar.md)). La reserva tiene estado propio porque, al liberarse los boletos, hay que seguir sabiendo qué ocurrió.

Estados de un boleto:

```mermaid
stateDiagram-v2
    disponible --> hold: reserva
    hold --> disponible: 10 min sin solicitar pago
    hold --> en_pago: solicita pago a tiempo
    en_pago --> vendido: pago exitoso
    en_pago --> disponible: rechazado o 5 min sin respuesta
```

Decisiones sobre el modelo:

- **Boletos individuales, sin butaca.** Cada boleto es identificable, sin la complejidad de elegir asiento. El comprador pide una cantidad y el sistema elige cuáles.
- **Reserva única que agrupa boletos.** Una "orden" y una "reserva" nacerían, cambiarían y terminarían juntas, así que son una sola entidad con un plazo y una clave de idempotencia.
- **Los boletos no copian la fecha de expiración**: la consultan en la reserva, para que no se desincronice.
- **El comprador no es una entidad propia.** Su identidad vive en Keycloak; la reserva guarda el `sub` del token en `comprador_id`.
- El diseño detallado de tablas, tipos e índices está en el [diseño de base de datos](04-database-design.md).

## 4. Interfaz de la API

| Endpoint | Acceso | Respuestas principales |
| --- | --- | --- |
| `POST /eventos` | `organizer` | 201 con el evento en el cuerpo y `Location` hacia `/eventos/{id}`; 400 si los datos son inválidos, la fecha no es futura o la capacidad supera el límite |
| `GET /eventos` | Público | 200 con una página (ordenada por `fecha`, paginación por cursor); lista los eventos que no han pasado, incluidos los agotados (con disponibilidad 0) |
| `GET /eventos/{id}` | Público | 200, también si el evento ya pasó; 404 |
| `POST /reservas` | `buyer` | 201; 200 si es un reintento con la misma cantidad; 400 si la cantidad no está entre 1 y 3; 409 si no alcanzan los boletos o si ya hay una reserva en curso con otra cantidad; 422 si el evento no existe; 409 si ya pasó |
| `GET /reservas/{id}` | `buyer`, solo dueño | 200; 404 |
| `POST /reservas/{id}/pago` | `buyer`, solo dueño | 202 ([reintento del pago](05-api-design.md#solicitar-el-pago-dos-veces-cierra-el-riesgo-2-del-diseño)); 404; 409 si la reserva expiró o ya terminó |

Reglas:

- **La identidad sale del token**, nunca del cuerpo. `POST /reservas` recibe solo `eventoId` y `cantidad`; si recibiera el comprador, cualquiera podría reservar a nombre de otro.
- **401, 403 y 404.** `401` sin token válido; `403` con token válido pero sin el rol; `404` ante una reserva ajena y se registra en logs. Un `403` sobre una reserva ajena confirmaría que existe. Ver [ADR-0005](adr/0005-404-en-recursos-ajenos.md).
- **Roles por operación.** Cada endpoint exige un rol; un token con ambos roles puede hacer lo que permita cualquiera, y un `organizer` recibe `403` en los endpoints de compra. La matriz completa está en el [diseño de la API](05-api-design.md#6-seguridad-en-el-contrato).
- **El estado se calcula al leer.** `GET /reservas/{id}` responde `expirada` si la reserva está `activa` y venció su plazo, o `pago_sin_confirmar` si está `en_pago` y pasaron 5 minutos, aunque la tarea de expiración no haya corrido. No modifica datos.
- **El pago es asíncrono.** Responde `202 Accepted` con `Location` hacia la reserva, y el cliente consulta `GET /reservas/{id}`. Se prefirió consulta periódica a SSE, WebSocket o webhook porque funciona con Swagger y es suficiente para la carga.
- **Consulta pública.** `GET /eventos` y `GET /eventos/{id}` no exigen token para que la demo se vea sin registrarse. Se acepta el riesgo de extracción de datos y abuso de cuotas, mitigado con cache y límite de peticiones.
- **Contrato ejecutable.** El contrato se escribe en [`openapi.yaml`](openapi.yaml) antes que el código y es la fuente de verdad; el código lo cumple y una prueba compara ambos. Ver el [diseño de la API](05-api-design.md#7-contrato-ejecutable).
- **Versión.** Las rutas cuelgan de `/v1`; en los documentos se escriben sin el prefijo. Ver el [diseño de la API](05-api-design.md#52-versionado).
- **Paginación por cursor.** `GET /eventos` entrega una página a la vez, ordenada por `fecha`. El cursor es opaco y estable aunque el conjunto cambie con el tiempo (los eventos salen al llegar su hora). Ver el [diseño de la API](05-api-design.md#35-paginación-del-listado) y el [ADR-0014](adr/0014-paginacion-por-cursor-y-consulta-de-evento.md).
- **Errores.** Todos usan el formato `application/problem+json` con un `codigo` estable, y una validación devuelve todos sus errores a la vez. El catálogo está en el [diseño de la API](05-api-design.md#4-errores) y la decisión en el [ADR-0015](adr/0015-errores-con-problem-details.md).
- **Dinero.** Los montos son números decimales con dos decimales, en MXN, y el servidor calcula el `importe` de la reserva. Ver el [diseño de la API](05-api-design.md#51-dinero) y el [ADR-0016](adr/0016-dinero-como-numero-decimal.md).
- **Reintentos.** Repetir `POST /reservas` con la misma cantidad devuelve la reserva existente (`200`), y repetir `POST /reservas/{id}/pago` también es seguro ([cuándo y qué responde](05-api-design.md#solicitar-el-pago-dos-veces-cierra-el-riesgo-2-del-diseño)). Así el cliente puede reintentar sin saber si su petición anterior llegó. El contrato completo (campos, validaciones y errores) está en el [diseño de la API](05-api-design.md) y la decisión en el [ADR-0013](adr/0013-reintento-de-reserva-con-clave-natural.md).
- **429.** Todos los endpoints pueden responder `429` con `Retry-After` al superar el límite.

## 5. Flujos principales

### `POST /eventos`

Valida token y rol, guarda el evento y crea sus boletos **en la misma transacción**, para que nunca exista un evento a medias.

### `GET /eventos`

Cache-aside: busca en Redis; si no está, consulta PostgreSQL y guarda el resultado con vencimiento. Cada página (cursor y límite) es una entrada del cache. Si Redis no responde, responde desde PostgreSQL.

### `GET /eventos/{id}`

Consulta PostgreSQL por clave primaria, sin cache, y cuenta los boletos disponibles del evento. Devuelve el evento aunque ya haya pasado, para que el comprador pueda ver el de una reserva anterior.

### `POST /reservas`

```
1. Valida el token                  -> 401
2. Revisa el límite de peticiones   -> 429
3. Valida el rol                    -> 403
4. Valida los datos (1 a 3)         -> 400
5. En UNA transacción:
     pone al día la reserva vencida del comprador, si la hay
       (activa -> expirada; en_pago pasados 5 min -> pago_sin_confirmar)
     si ya tiene una en curso       -> 200 con ella (misma cantidad) o 409 (otra)
     comprueba que el evento exista      -> 422
     y que no haya pasado                -> 409
     toma los boletos libres        -> 409 si no alcanzan
     crea la reserva                -> si el índice la rechaza por una carrera,
                                       deshace y repite la comprobación anterior
6. Después del commit, invalida el cache
<- 201 con la reserva (200 si era un reintento)
```

Se rechaza primero lo barato, antes de tocar la base de datos.

### `POST /reservas/{id}/pago`

```
1. Comprueba que la reserva exista y sea del comprador -> 404
2. En UNA transacción:
     actualización condicional de la reserva: activa y dentro de su plazo
       -> en_pago, y guarda la clave de idempotencia
     pasa los boletos de la reserva a en_pago
     registra el mensaje en el outbox
3. Si la actualización no modificó filas, relee la reserva:
     en_pago dentro de 5 minutos             -> 202 igual que la primera vez, sin cambiar nada
     expiró, terminó o venció los 5 minutos  -> 409
<- 202 Accepted
Después: el publicador lo envía a RabbitMQ y el consumidor lo procesa
```

### Procesamiento del pago (consumidor)

```
1. Recibe "pago solicitado"
2. Comprueba el estado y el plazo de la reserva
     estado final                -> no hace nada (duplicado o ya resuelto)
     en_pago dentro de 5 minutos -> sigue en el paso 3
     en_pago fuera de plazo      -> la pasa a pago_sin_confirmar (libera sus boletos)
                                    y sigue como el caso siguiente
     pago_sin_confirmar          -> no cobra; consulta al proveedor por la clave:
                                      hubo cobro    -> requiere_reembolso
                                      no hubo cobro -> expirada
3. Llama al proveedor con la clave de idempotencia
4. Éxito dentro del plazo:   reserva pagada y boletos vendidos; se registra la notificación
   Éxito fuera de plazo:     requiere_reembolso
   Rechazo dentro del plazo: reserva rechazada y boletos disponibles
   Rechazo fuera de plazo:   no hubo cobro -> expirada (pasando por pago_sin_confirmar,
                             que libera sus boletos)
```

## 6. Decisiones de diseño

### 6.1 Expiración que no depende de una tarea programada

**Problema.** Render suspende la aplicación y la tarea programada no corre; un boleto vencido seguiría bloqueado.

**Decisión.** La fuente de verdad es la fecha límite guardada (`expira_en`), no que la tarea haya corrido.

- La consulta cuenta como disponibles los boletos con `hold` vencido, **sin modificarlos** (un `GET` no debe escribir).
- La reserva puede tomar esos boletos de forma atómica. Si no, se mostrarían disponibles y la reserva fallaría.
- La tarea solo pone al día los estados. El mismo principio aplica al límite de 5 minutos de `en_pago`.

**Costo.** Consultas algo más complejas.

### 6.2 Concurrencia: no sobrevender

**Problema.** *Check-then-act*: Ana y Bruno leen que queda 1 boleto, ambos creen que alcanza, ambos lo apartan.

**Decisión.** El control vive en la base de datos, con `SELECT ... FOR UPDATE SKIP LOCKED` dentro de una transacción; si no se obtiene la cantidad pedida, se deshace todo y se responde `409`. Ver [ADR-0001](adr/0001-skip-locked-para-reservar-boletos.md).

**Alternativas descartadas.** Una transacción sola (con `READ COMMITTED` dos pueden leer lo mismo), un procedimiento almacenado (cambia dónde vive el código, no la concurrencia), `synchronized` (solo protege una instancia) y bloqueo optimista (muchos reintentos con alta competencia).

**Costo.** Alguna petición puede rechazarse aunque un reintento la lograría.

### 6.3 Una reserva en curso por comprador y evento

**Problema.** Dos peticiones simultáneas del mismo comprador. `SKIP LOCKED` no ayuda: bloquea filas existentes y aquí aún no hay ninguna.

**Decisión.** Índice único parcial sobre `(comprador_id, evento_id)` para estados `activa` y `en_pago`. Antes de insertar, se pone al día la reserva vencida del comprador (`activa` a `expirada`; `en_pago` a `pago_sin_confirmar`) y se busca su reserva en curso: si la cantidad coincide se devuelve (`200`, un reintento) y si difiere se responde `409`. La búsqueda va **antes** de tomar boletos: si fuera después, un reintento con pocos boletos restantes recibiría un `409` de "no alcanzan" en lugar de su reserva. Ver [ADR-0002](adr/0002-indice-unico-parcial-reserva-en-curso.md), [ADR-0013](adr/0013-reintento-de-reserva-con-clave-natural.md) y el [diseño de la API](05-api-design.md#reintento-de-post-reservas).

**Alternativa descartada.** Consulta previa o trigger: ninguno ve la fila no confirmada de otra transacción.

### 6.4 Pago solicitado cerca del límite de tiempo

**Problema.** El comprador solicita el pago en el minuto 9:59 y el mensaje se procesa en el 10:03; la expiración liberaría el boleto con un cobro en curso.

**Decisión.** Estado `en_pago`, que la expiración de 10 minutos no toca, con su propio límite de 5 minutos. Cuenta el momento en que el servidor acepta la solicitud, con el reloj de la base de datos (el único que se usa para los plazos). Un éxito posterior a los 5 minutos no concreta la venta y queda como `requiere_reembolso`. Sin respuesta en 5 minutos, la reserva pasa a `pago_sin_confirmar`, un estado no final que se resuelve después. Ver [ADR-0003](adr/0003-estado-en-pago-con-limite-propio.md) y [ADR-0017](adr/0017-estado-pago-sin-confirmar.md).

**Costo.** Un boleto puede quedar apartado hasta unos 15 minutos.

### 6.5 Idempotencia del pago

**Problema.** El cobro sale bien, la aplicación se cae antes de guardar y RabbitMQ reentrega el mensaje.

**Decisión.** Clave de idempotencia generada **una sola vez** al aceptar la solicitud, guardada antes de publicar y enviada al proveedor en cada intento. El proveedor devuelve el resultado original sin cobrar de nuevo y la base no registra otra venta. Ver [ADR-0010](adr/0010-clave-de-idempotencia-del-pago.md).

### 6.6 Entrega de mensajes

**Problema (dual write).** Guardar en PostgreSQL y publicar en RabbitMQ son dos sistemas sin transacción común. Guardar y luego publicar puede dejar la reserva en `en_pago` sin nadie que la procese; publicar y luego guardar puede cobrar algo que figura como no pagado.

**Decisión.** Transactional Outbox. Ver [ADR-0004](adr/0004-transactional-outbox.md); los reintentos y la Dead Letter Queue están en el [ADR-0012](adr/0012-reintentos-y-dead-letter-queue.md).

- La entrega es "al menos una vez": puede haber duplicados y la clave de idempotencia los cubre.
- Fallos temporales: hasta 3 intentos con pausa creciente y después Dead Letter Queue. Mensajes mal formados: directo a la Dead Letter Queue.

### 6.7 Cache de disponibilidad

- Cache-aside, TTL de **30 segundos**, configurable. Ver [ADR-0011](adr/0011-cache-de-disponibilidad-la-base-decide.md).
- El listado se pagina por cursor, así que hay una entrada por cursor y límite. Se invalidan incrementando un número de versión que forma parte de la clave, en lugar de borrar cada entrada; las anteriores vencen solas por el TTL.
- Se invalida después del commit. El vencimiento de un hold no invalida nada: el TTL limita el atraso.
- Redis caído: responde desde PostgreSQL, con un tiempo de espera corto hacia Redis.
- Las reservas deciden **siempre** contra PostgreSQL: el cache sirve para mostrar, la base de datos sirve para decidir.
- Si falla la invalidación, la operación es exitosa y se registra el error. No se crea un worker: el error se corrige solo al vencer el TTL, mientras que un pago perdido no.

Con 100 consultas por segundo y un registro en cache, un TTL de 30 s hace unas 2 consultas por minuto a la base; subirlo a 5 minutos ahorra muy poco más y empeora mucho el dato.

### 6.8 Límite de peticiones

60 por minuto por IP en la consulta pública y 30 por minuto por usuario en los endpoints autenticados (valores iniciales, configurables). El contador vive en la memoria de la aplicación porque hay una sola instancia. Ver [ADR-0006](adr/0006-rate-limit-en-memoria.md). Frena abusos sencillos, no un DDoS distribuido.

## 7. Trade-offs

| Elegí | En lugar de | Gano | Pierdo | Lo revisaría si |
| --- | --- | --- | --- | --- |
| Admisión general | Butacas numeradas | Modelo y concurrencia más simples | El comprador no elige asiento | El venue tuviera asientos asignados |
| Todo o nada | Reserva parcial | Nadie recibe una cantidad que no pidió | Debe volver a intentar | El negocio prefiriera vender lo que quede |
| Máximo 3 y una reserva en curso | Sin límites | Menos acaparamiento | No sirve a grupos grandes; no limita compras repetidas | Hubiera ventas por grupo |
| Sin cancelación | Permitir cancelar | Menos alcance y estados | Boletos apartados hasta que expiren | Hubiera mucha demanda insatisfecha |
| Estado `en_pago` | Expirar siempre a los 10 min | No se libera un boleto con cobro en curso | Más tiempo apartado y un estado más | El proveedor respondiera de inmediato |
| Pago asíncrono con consulta periódica | Esperar la respuesta, o webhook | La petición no depende del proveedor | El cliente debe consultar | Hubiera una interfaz que necesitara avisos al instante |
| Transactional Outbox | Publicar directo | No se pierde el mensaje | Una tabla, un proceso y algo de demora | Perder un mensaje no tuviera consecuencias |
| 3 intentos y DLQ | Reintentar siempre | Un mensaje dañado no se repite sin fin | Alguien debe revisar la DLQ | Las fallas duraran más que los reintentos |
| Control en la base de datos | `synchronized` | Funciona con varias instancias | La lógica depende de la base | La fuente de verdad cambiara de sistema |
| `SKIP LOCKED` | Bloqueo optimista o con espera | Poca espera con mucha competencia | Algún 409 evitable | Se eligieran butacas concretas |
| Índice único parcial | Consulta previa o trigger | La unicidad queda garantizada | Poner al día antes de insertar | La regla permitiera varias reservas |
| Clave natural (comprador, evento) para reintentar la reserva | Header `Idempotency-Key` | Sin guardar claves ni definir su vigencia | No distingue un reintento de una segunda petición con la misma cantidad | Un cliente no pudiera apoyarse en esa pareja |
| Listar los eventos agotados con disponibilidad 0 | Ocultarlos | El evento no aparece y desaparece cuando expiran holds | Listado algo más largo | Hubiera muchos eventos agotados que filtrar |
| Expiración al consultar y reservar | Depender solo de la tarea | Correcto aunque la app haya dormido | Consultas más complejas | Afectara el rendimiento |
| Cache con TTL de 30 s | Sin cache o TTL largo | Menos carga en la base | Datos algo atrasados | La medición mostrara que no ayuda |
| Consulta pública | Exigir sesión | La demo se ve sin registrarse | Más expuesta a abuso | Los datos fueran sensibles |
| Paginación por cursor | Por desplazamiento | Estable aunque el conjunto cambie con el tiempo | Consulta, cursor opaco e índice propios; no se puede saltar a una página | Hubiera una interfaz que necesitara ir a una página concreta |
| `GET /eventos/{id}` | Copiar el nombre del evento en la reserva | La reserva no depende de la forma del evento | Un endpoint más | El evento tuviera datos que no deban ser públicos |
| 404 en recursos ajenos | 403 | No se revela qué existe | Depurar cuesta más | La existencia no fuera sensible |
| Rate limit en memoria | Redis | Sin llamadas ni cuota extra | No se comparte y se pierde al reiniciar | Hubiera más de una instancia |
| Monolito modular | Microservicios | Menos operación | Todo se despliega junto | Equipos o cargas necesitaran separarse |
| Servicios gratuitos | Planes de pago | Costo cero | Suspensión, cuotas y menos garantías | Hubiera usuarios reales |
| Keycloak en Cloud-IAM | Alojarlo o cambiar de herramienta | Conservo Keycloak sin operarlo | Sin respaldos, exportación ni SLA | Sus términos o límites no sirvieran |

## 8. Riesgos y preguntas abiertas

1. **Términos de Cloud-IAM:** ¿piden tarjeta o eliminan instancias inactivas? Verificar antes de registrarse.
2. ~~**Pago solicitado dos veces**~~ **(resuelto):** ver el [diseño de la API](05-api-design.md#solicitar-el-pago-dos-veces-cierra-el-riesgo-2-del-diseño).
3. **Aplicación suspendida:** el publicador y el consumidor tampoco corren mientras Render duerme. Conviene probar ese caso.
4. **Límites del rate limit:** son propuesta inicial, no calculados a partir de las cuotas de los servicios.
5. **IP real:** detrás del proxy de Render, hay que decidir cómo obtenerla.
6. **Compras repetidas:** nada impide pagar y volver a reservar; es una limitación aceptada.
7. **Usuario con ambos roles:** podría reservar boletos de su propio evento. La demo no crea usuarios con los dos roles; se acepta como limitación.

## 9. Índice de ADRs

| ADR | Decisión |
| --- | --- |
| [0001](adr/0001-skip-locked-para-reservar-boletos.md) | `SKIP LOCKED` en PostgreSQL para reservar boletos |
| [0002](adr/0002-indice-unico-parcial-reserva-en-curso.md) | Índice único parcial para una reserva en curso |
| [0003](adr/0003-estado-en-pago-con-limite-propio.md) | Estado `en_pago` con límite propio |
| [0004](adr/0004-transactional-outbox.md) | Transactional Outbox para publicar mensajes |
| [0005](adr/0005-404-en-recursos-ajenos.md) | `404` ante recursos ajenos |
| [0006](adr/0006-rate-limit-en-memoria.md) | Rate limit en memoria |
| [0007](adr/0007-fk-en-boleto-hacia-reserva.md) | Relacionar el boleto con su reserva mediante una clave foránea en el boleto |
| [0008](adr/0008-actualizaciones-condicionales-con-plazo.md) | Actualizaciones condicionales con el plazo en el `WHERE` |
| [0009](adr/0009-comprador-sin-tabla-propia.md) | Comprador identificado por el token, sin tabla propia |
| [0010](adr/0010-clave-de-idempotencia-del-pago.md) | Clave de idempotencia del pago, generada una sola vez |
| [0011](adr/0011-cache-de-disponibilidad-la-base-decide.md) | Cache de disponibilidad en Redis; el cache muestra y la base de datos decide |
| [0012](adr/0012-reintentos-y-dead-letter-queue.md) | Reintentos limitados y Dead Letter Queue para los mensajes de pago |
| [0013](adr/0013-reintento-de-reserva-con-clave-natural.md) | Reintento de `POST /reservas` con clave natural (comprador, evento) |
| [0014](adr/0014-paginacion-por-cursor-y-consulta-de-evento.md) | Paginación del listado por cursor y consulta de un evento por id |
| [0015](adr/0015-errores-con-problem-details.md) | Errores con Problem Details y un `codigo` estable |
| [0016](adr/0016-dinero-como-numero-decimal.md) | Los montos viajan como número decimal con dos decimales, en MXN |
| [0017](adr/0017-estado-pago-sin-confirmar.md) | Estado `pago_sin_confirmar` para el pago que no respondió a tiempo |
| [0018](adr/0018-modulos-del-monolito-y-sentido-de-dependencias.md) | Módulos de negocio del monolito y dependencias en un solo sentido |
