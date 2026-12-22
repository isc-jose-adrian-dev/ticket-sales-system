# Sistema de Reservas y Venta de Boletos

API REST de reservas y venta de boletos para eventos: control de concurrencia sin sobreventa, holds con expiración automática, procesamiento asíncrono e idempotente de pagos con RabbitMQ, cache con Redis y autenticación con Keycloak.

> **Estado: diseño avanzado, implementación iniciada.** Spec, backlog, diseño del sistema, diseño de base de datos, diseño de la API con su contrato OpenAPI (revisado con una prueba en papel) y 18 ADRs están escritos. El código es por ahora la estructura base (T01): esqueleto de Spring Boot, módulos vacíos y `Dockerfile`. Las demás tareas del [backlog](docs/02-backlog-tasks.md) están pendientes. Todo lo que este README describe como funcionalidad es el alcance diseñado, no algo ya construido.

## Índice

1. [Qué es y para qué sirve](#qué-es-y-para-qué-sirve)
2. [Si te incorporas al proyecto: por dónde empezar](#si-te-incorporas-al-proyecto-por-dónde-empezar)
3. [Alcance funcional](#alcance-funcional)
4. [Reglas de negocio que no se pueden olvidar](#reglas-de-negocio-que-no-se-pueden-olvidar)
5. [Arquitectura](#arquitectura)
6. [Modelo de datos y estados](#modelo-de-datos-y-estados)
7. [API](#api)
8. [Decisiones de diseño](#decisiones-de-diseño)
9. [Objetivos de calidad](#objetivos-de-calidad)
10. [Stack](#stack)
11. [Plan de construcción](#plan-de-construcción)
12. [Cómo trabajar en el proyecto](#cómo-trabajar-en-el-proyecto)
13. [Cómo ejecutar](#cómo-ejecutar)
14. [Riesgos y preguntas abiertas](#riesgos-y-preguntas-abiertas)
15. [Fuera de alcance](#fuera-de-alcance)
16. [Mapa de la documentación](#mapa-de-la-documentación)

## Qué es y para qué sirve

Es un proyecto de portafolio backend (búsqueda de empleo como desarrollador backend senior). Su propósito es demostrar, con código y despliegue reales, dominio de lo que la experiencia previa no cubrió en producción: **concurrencia real, mensajería asíncrona, cache, resiliencia, CI/CD y despliegue en la nube**.

El alcance es deliberadamente acotado: **no busca ser un producto de ticketing completo**. Cuando dudes si algo entra, la pregunta es si aporta señal técnica ante un entrevistador senior; si no, queda fuera (ver [Fuera de alcance](#fuera-de-alcance)). Por eso cada decisión de diseño está justificada por escrito, con su costo y las alternativas descartadas.

Prioridades del diseño, en este orden:

1. **No sobrevender** boletos ni cobrar dos veces.
2. Que la consulta de disponibilidad sea rápida bajo carga.
3. Funcionar con **costo cero** en servicios gratuitos, con una demo que cualquiera pueda probar.

## Si te incorporas al proyecto: por dónde empezar

Lectura recomendada, en este orden (unos 45 minutos):

| # | Documento | Para qué |
| --- | --- | --- |
| 1 | Este README | Visión general y mapa |
| 2 | [Spec](docs/01-spec.md) | **Qué** debe hacer el sistema: requisitos `RF-xx`/`RNF`, criterios de aceptación |
| 3 | [Diseño del sistema](docs/03-system-design.md) | **Cómo** y **por qué**: arquitectura, flujos, decisiones y trade-offs |
| 4 | [Diseño de la API](docs/05-api-design.md) | Contrato de cada endpoint, errores y convenciones; el contrato ejecutable está en [`docs/openapi.yaml`](docs/openapi.yaml) |
| 5 | [Diseño de base de datos](docs/04-database-design.md) | Esquema, restricciones, índices, concurrencia y migraciones |
| 6 | [Backlog](docs/02-backlog-tasks.md) | Qué construir, en qué orden y cómo se valida cada tarea |
| 7 | [ADRs](docs/adr/) | Las decisiones más difíciles de revertir, una por archivo |

Para retomar el trabajo: abre el backlog, busca la primera tarea en `To do` cuyas dependencias estén cumplidas (ver [Plan de construcción](#plan-de-construcción)), y revisa si existe su desglose en `docs/tasks/<ID>.md` (por ejemplo [`T01.md`](docs/tasks/T01.md)).

**Si dos documentos se contradicen**, el contrato [`docs/openapi.yaml`](docs/openapi.yaml) manda sobre la API y los ADRs sobre sus decisiones; el resto se corrige para que coincida. Corrige el que quedó atrasado en el mismo PR: cada cambio de diseño se propaga a spec, backlog y diseños derivados.

## Alcance funcional

1. El **organizador** crea eventos (nombre, fecha, venue, capacidad y precio en MXN); el sistema genera sus boletos según la capacidad, con admisión general (sin butacas).
2. Cualquier **visitante**, sin autenticarse, consulta los eventos futuros (listado paginado) y un evento por id, con su disponibilidad.
3. El **comprador** reserva de 1 a 3 boletos de un evento:
   - Se apartan todos o ninguno; si no alcanzan, se indica cuántos quedan.
   - El apartado (*hold*) dura 10 minutos; si no se solicita el pago, los boletos se liberan.
   - Cada comprador puede tener una sola reserva en curso por evento.
4. El **pago** se procesa de forma asíncrona y el comprador consulta el resultado en su reserva:
   - Los reintentos no generan cobros ni ventas duplicadas.
   - Sin respuesta del proveedor en 5 minutos, los boletos se liberan; un cobro exitoso posterior queda marcado como `requiere_reembolso`.
5. Al confirmarse la compra, se registra una notificación (log/evento).

El pago es **simulado**: no hay integración con pasarelas reales.

| Actor | Rol en Keycloak | Qué hace |
| --- | --- | --- |
| Visitante | Sin autenticación | Consulta eventos y disponibilidad |
| Organizador | `organizer` | Crea eventos; no puede reservar ni comprar (`403` en los endpoints de compra) |
| Comprador | `buyer` | Reserva, paga y consulta sus reservas |

## Reglas de negocio que no se pueden olvidar

Son las que más fácilmente se rompen al implementar. Todas están justificadas en el [diseño del sistema](docs/03-system-design.md#6-decisiones-de-diseño).

- **El tiempo manda, no la tarea de expiración.** Render gratuito suspende la app tras 15 min sin tráfico, así que la tarea programada puede no correr. La fuente de verdad es la fecha límite guardada (`expira_en`): un boleto con hold vencido **cuenta como disponible y puede reservarse** aunque nadie lo haya liberado; y `GET /reservas/{id}` calcula `expirada` al leer. **Un `GET` nunca escribe.**
- **Todo o nada.** Una reserva aparta todos los boletos pedidos o ninguno.
- **La identidad sale del token** (`sub`), nunca del cuerpo de la petición.
- **Un rol es un permiso sobre operaciones, no un rango.** Cada endpoint exige un rol y un token pasa si lo trae; con ambos roles se puede hacer lo que permita cualquiera. El rol se comprueba **antes** de buscar el recurso (un `organizer` en `GET /reservas/{id}` recibe `403`, no `404`). Ver la [matriz de acceso](docs/05-api-design.md#6-seguridad-en-el-contrato).
- **Reserva ajena → `404`**, no `403`, y se registra en logs ([ADR-0005](docs/adr/0005-404-en-recursos-ajenos.md)).
- **Los reintentos son seguros.** Repetir `POST /reservas` con la misma cantidad devuelve la reserva existente (`200`); repetir `POST /reservas/{id}/pago` también es seguro ([cuándo y qué responde](docs/05-api-design.md#solicitar-el-pago-dos-veces-cierra-el-riesgo-2-del-diseño)). Repetir `POST /reservas` con otra cantidad responde `409` con el id de la existente.
- **Antes de insertar se pone al día la reserva vencida del comprador** (`activa` a `expirada`; `en_pago` pasados 5 minutos a `pago_sin_confirmar`), porque el índice único parcial no compara contra la hora y, sin esto, una reserva vencida bloquearía una nueva si la tarea no corrió.
- **La reserva en curso se busca antes de tomar boletos**; si fuera después, un reintento recibiría "no alcanzan" en lugar de su reserva.
- **`en_pago` tiene su propio límite de 5 minutos** y la expiración de 10 minutos no lo toca. Un cobro exitoso fuera de plazo nunca se descarta: se marca `requiere_reembolso`. Sin respuesta en 5 minutos, la reserva pasa a `pago_sin_confirmar`, que **no es final**, para que el comprador no la dé por perdida.
- **Idempotencia del pago:** la clave se genera **una sola vez**, al aceptar la solicitud, se guarda antes de publicar y se envía al proveedor en cada intento.
- **Nunca llamar al proveedor de pagos dentro de una transacción de base de datos.**
- **Transiciones de estado = actualizaciones condicionales** con estado de origen y plazo en el `WHERE`, verificando las filas modificadas ([ADR-0008](docs/adr/0008-actualizaciones-condicionales-con-plazo.md)). En transacciones que cambian estados, se actualiza primero `reserva` y después `boleto` (evita deadlocks), y la liberación filtra siempre por `reserva_id`.
- **El cache sirve para mostrar; la base de datos, para decidir.** Las reservas nunca consultan Redis. Si Redis cae, se responde desde PostgreSQL; si falla la invalidación, la operación no falla.
- **Esquema solo con Flyway**, nunca `ddl-auto`. Una migración ya integrada a `main` no se edita: se corrige con otra.
- **Dinero:** `BigDecimal` en Java, `NUMERIC` en base, número decimal con exactamente dos decimales y notación plana en la API (`750.00`). Moneda siempre MXN.
- **Fechas:** `Instant` / `TIMESTAMPTZ`; las respuestas van siempre en UTC (`Z`); una fecha sin zona horaria en la petición responde `400`.

## Arquitectura

```mermaid
flowchart TD
    Cliente["Cliente (Swagger UI)"] -->|login| KC["Keycloak"]
    Cliente --> API["API Spring Boot"]
    API --> PG[("PostgreSQL")]
    API --> Redis[("Redis")]
    Pub["Publicador del outbox"] --> PG
    Pub --> MQ[("RabbitMQ")]
    MQ --> Cons["Consumidor de pagos"]
    Cons --> Prov["Proveedor de pagos (simulado)"]
    Cons --> PG
    Exp["Tarea de expiración"] --> PG
```

Es un **monolito modular**: el publicador del outbox, el consumidor de pagos y la tarea de expiración forman parte de la misma aplicación y se muestran aparte porque se ejecutan por su cuenta. Los módulos del código y el sentido de sus dependencias están en el [ADR-0018](docs/adr/0018-modulos-del-monolito-y-sentido-de-dependencias.md).

| Componente | Responsabilidad |
| --- | --- |
| API | Valida el token, aplica el límite de peticiones y atiende los endpoints |
| PostgreSQL | **Fuente de verdad**: eventos, boletos, reservas y mensajes pendientes |
| Redis | Cache de la consulta de disponibilidad (TTL 30 s) |
| Publicador del outbox | Envía a RabbitMQ los mensajes pendientes guardados en PostgreSQL |
| RabbitMQ | Entrega los mensajes de "pago solicitado" (hasta 3 intentos y Dead Letter Queue) |
| Consumidor de pagos | Llama al proveedor, registra el resultado y marca la venta |
| Tarea de expiración | Pone al día los estados de las reservas vencidas |
| Keycloak | Emite los tokens y define los roles; la API valida la firma con su clave pública, sin consultarlo en cada petición |

### Flujo de compra

```mermaid
sequenceDiagram
    actor C as Comprador
    participant API
    participant DB as PostgreSQL
    participant MQ as RabbitMQ
    participant W as Consumidor
    C->>API: POST /reservas (eventoId, cantidad)
    API->>DB: SKIP LOCKED + crea reserva (hold, 10 min)
    API-->>C: 201 reserva activa
    C->>API: POST /reservas/{id}/pago
    API->>DB: reserva y boletos a en_pago + clave + outbox (1 transacción)
    API-->>C: 202 Accepted
    DB-->>MQ: el publicador envía el mensaje
    MQ->>W: pago solicitado
    W->>W: proveedor simulado (con clave de idempotencia)
    W->>DB: pagada y vendido, o rechazada y disponible
    C->>API: GET /reservas/{id} (consulta periódica)
    API-->>C: estado final
```

## Modelo de datos y estados

Entidades: **Evento**, **Boleto**, **Reserva** y **Mensaje outbox**. El comprador no tiene tabla propia: la reserva guarda el `sub` del token en `comprador_id` ([ADR-0009](docs/adr/0009-comprador-sin-tabla-propia.md)). Detalle de columnas, restricciones e índices en el [diseño de base de datos](docs/04-database-design.md).

```mermaid
erDiagram
    EVENTO ||--o{ BOLETO : tiene
    EVENTO ||--o{ RESERVA : recibe
    RESERVA |o--o{ BOLETO : aparta
    RESERVA ||--o| MENSAJE_OUTBOX : genera
```

Estados del **boleto**:

```mermaid
stateDiagram-v2
    disponible --> hold: reserva
    hold --> disponible: 10 min sin solicitar pago
    hold --> en_pago: solicita pago a tiempo
    en_pago --> vendido: pago exitoso
    en_pago --> disponible: rechazado o 5 min sin respuesta
```

Estados de la **reserva**: `activa`, `en_pago`, `pago_sin_confirmar`, `pagada`, `rechazada`, `expirada`, `requiere_reembolso`. Los finales son `pagada`, `rechazada`, `expirada` y `requiere_reembolso`; `pago_sin_confirmar` (el proveedor no respondió en 5 minutos) **no es final** y se resuelve a `requiere_reembolso` o a `expirada` ([ADR-0017](docs/adr/0017-estado-pago-sin-confirmar.md)). Tiene estado propio porque, al liberarse los boletos, hay que seguir sabiendo qué ocurrió.

**Boleto disponible** significa una sola cosa en todo el sistema (A2, A3 y A4 del diseño de base de datos): está `disponible`, o está en `hold` con su reserva vencida, o está en `en_pago` con más de 5 minutos sin respuesta. Escríbelo en un solo lugar del código.

## API

Todas las rutas cuelgan de `/v1`; en los documentos se escriben sin el prefijo. Swagger UI y las rutas operativas quedan fuera de él. Contrato completo (campos, validaciones y errores) en el [diseño de la API](docs/05-api-design.md). El contrato ejecutable, fuente de verdad, está en [`docs/openapi.yaml`](docs/openapi.yaml).

| Endpoint | Acceso | Respuestas principales |
| --- | --- | --- |
| `POST /eventos` | `organizer` | `201` con el evento y `Location`; `400` si hay datos inválidos |
| `GET /eventos` | Público | `200` con `{ datos, siguiente }`; paginación por cursor (`limite` 1–50, 20 por defecto; `despues` opaco), ordenada por `fecha` e `id`; incluye agotados con `boletosDisponibles: 0` |
| `GET /eventos/{id}` | Público | `200`, también si el evento ya pasó; `404` |
| `POST /reservas` | `buyer` | `201`; `200` si es reintento con la misma cantidad; `400` cantidad fuera de 1–3; `409` no alcanzan, otra cantidad en curso o evento pasado; `422` evento inexistente |
| `GET /reservas/{id}` | `buyer`, solo dueño | `200` con `id`, `eventoId`, `estado`, `cantidad`, `importe`, `venceEn`; `404` |
| `POST /reservas/{id}/pago` | `buyer`, solo dueño | `202` (también en un reintento dentro del plazo de `en_pago`); `404`; `409` si expiró, ya terminó o venció ese plazo |

Convenciones transversales:

- **Errores:** `application/problem+json` (RFC 9457) con un `codigo` estable (`validacion`, `boletos_insuficientes`, `reserva_en_curso`, `evento_pasado`, `reserva_no_pagable`, `evento_no_encontrado`, …). El cliente decide con `codigo`, nunca con `detail`. Una validación devuelve **todos** sus errores a la vez. Nunca se exponen trazas ni nombres de restricciones.
- **Orden de comprobaciones:** `401` → `429` → `403` → `400` → `422`/`409`.
- **Seguridad:** el `401` incluye `WWW-Authenticate: Bearer` y, junto con el `403`, usa el formato de error de la API (Spring Security los devuelve vacíos por defecto). En un endpoint público, un token inválido se ignora (Spring lo rechaza por defecto).
- **Rechazo de campos desconocidos** o controlados por el servidor (`id`, `boletosDisponibles`): `400`. Spring los ignora por defecto, así que hay que configurarlo.
- **Límite de peticiones:** `429` con `Retry-After`; 60/min por IP en la consulta pública y 30/min por usuario en los autenticados (configurables).
- **Nombres:** JSON en `camelCase`; valores de `estado` y `codigo` en minúsculas con guion bajo.

## Decisiones de diseño

| Problema | Decisión | Costo aceptado | ADR |
| --- | --- | --- | --- |
| Sobreventa | `SELECT ... FOR UPDATE SKIP LOCKED` en PostgreSQL, en lugar de candados en la aplicación | Puede rechazar una reserva que un reintento sí lograría | [0001](docs/adr/0001-skip-locked-para-reservar-boletos.md) |
| Dos reservas simultáneas del mismo comprador | Índice único parcial `(comprador_id, evento_id)` en `activa` y `en_pago` | Hay que poner al día la reserva vencida del comprador (`expirada` o `pago_sin_confirmar`) antes de insertar | [0002](docs/adr/0002-indice-unico-parcial-reserva-en-curso.md) |
| Pago solicitado al límite del plazo | Estado `en_pago` con su propio límite de 5 minutos | Los boletos pueden quedar apartados hasta ~15 min | [0003](docs/adr/0003-estado-en-pago-con-limite-propio.md) |
| Guardar en la base y publicar en la cola | Transactional Outbox, entrega "al menos una vez" | Una tabla y un proceso adicionales | [0004](docs/adr/0004-transactional-outbox.md) |
| Revelar qué reservas existen | `404` ante recursos ajenos | Depurar cuesta más | [0005](docs/adr/0005-404-en-recursos-ajenos.md) |
| Abuso de la API | Rate limit en memoria | Solo sirve con una instancia y se reinicia con la aplicación | [0006](docs/adr/0006-rate-limit-en-memoria.md) |
| Relación boleto–reserva | FK en el boleto (`boleto.reserva_id`), sin tabla intermedia | Sin historial por boleto | [0007](docs/adr/0007-fk-en-boleto-hacia-reserva.md) |
| Carreras entre pago y expiración | Actualizaciones condicionales con el plazo en el `WHERE` | Revisar siempre las filas modificadas | [0008](docs/adr/0008-actualizaciones-condicionales-con-plazo.md) |
| Datos del comprador | Identificado solo por el token, sin tabla propia | Sin integridad referencial hacia el comprador | [0009](docs/adr/0009-comprador-sin-tabla-propia.md) |
| Cobros y ventas duplicados | Clave de idempotencia generada una vez | Guardarla y enviarla en cada intento | [0010](docs/adr/0010-clave-de-idempotencia-del-pago.md) |
| Mensajes que no se pueden procesar | Hasta 3 intentos y Dead Letter Queue | Alguien debe revisar esa cola | [0012](docs/adr/0012-reintentos-y-dead-letter-queue.md) |
| Muchas consultas de disponibilidad | Cache en Redis, TTL de 30 s, invalidación por número de versión en la clave | El conteo puede estar algo atrasado | [0011](docs/adr/0011-cache-de-disponibilidad-la-base-decide.md) |
| Reintento de una reserva cuya respuesta se perdió | Clave natural (comprador, evento): `200` con la reserva existente si la cantidad coincide | No distingue un reintento de una segunda petición igual | [0013](docs/adr/0013-reintento-de-reserva-con-clave-natural.md) |
| Listado de eventos que crece y cambia con el tiempo | Paginación por cursor y `GET /eventos/{id}` | No se salta a una página ni hay total | [0014](docs/adr/0014-paginacion-por-cursor-y-consulta-de-evento.md) |
| Errores que el cliente pueda corregir sin leer el servidor | Problem Details (RFC 9457) con `codigo` estable y todos los errores a la vez | Spring no lo hace por defecto: hay que configurarlo | [0015](docs/adr/0015-errores-con-problem-details.md) |
| Dinero en el JSON | Número decimal con dos decimales, en MXN; el servidor calcula los totales | Un cliente JavaScript que haga aritmética con él puede perder exactitud | [0016](docs/adr/0016-dinero-como-numero-decimal.md) |
| Pago que no responde a tiempo | Estado `pago_sin_confirmar`, no final, que se resuelve a `requiere_reembolso` o `expirada` | Un estado más y su transición | [0017](docs/adr/0017-estado-pago-sin-confirmar.md) |
| Fronteras dentro de una sola aplicación | Módulos por funcionalidad con dependencias en un solo sentido | El compilador no vigila las fronteras | [0018](docs/adr/0018-modulos-del-monolito-y-sentido-de-dependencias.md) |

La tabla completa de trade-offs, con "lo revisaría si…", está en el [diseño del sistema](docs/03-system-design.md#7-trade-offs). Antes de cambiar una decisión, lee su ADR: dice qué supuesto la sostiene y cuándo se revisaría. Si la cambias, agrega un ADR nuevo en lugar de reescribir el anterior.

## Objetivos de calidad

| Categoría | Criterio medible |
| --- | --- |
| Concurrencia | 0 sobreventas en prueba con N hilos simultáneos |
| Resiliencia | Reprocesar un mismo mensaje de pago no genera doble cobro ni doble venta |
| Rendimiento | p95 < 300 ms en la primera página de `GET /eventos`, con k6 (1 evento, 500 boletos, 100 usuarios concurrentes, servicio ya activo) |
| Observabilidad | Logs estructurados por cada hold, confirmación y expiración |
| Seguridad | 401 sin token válido; 403 sin el rol requerido; 404 ante una reserva ajena |
| Protección contra abuso | 429 con `Retry-After` al superar 60/min por IP (consulta pública) o 30/min por usuario (autenticados) |
| Expiración consistente | Un boleto con hold vencido aparece disponible y puede reservarse aunque la tarea de expiración no haya corrido |

## Stack

| Componente | Local | Producción |
| --- | --- | --- |
| API (Java + Spring Boot, monolito modular) | Perfil `local` | Render |
| PostgreSQL (migraciones con Flyway) | Docker Compose | Neon |
| Redis (cache) | Docker Compose | Upstash |
| RabbitMQ (mensajería) | Docker Compose | CloudAMQP |
| Autenticación y roles (Keycloak) | Docker | Cloud-IAM (plan Freemium) |

Además: Docker, OpenAPI/Swagger, GitHub Actions y TDD en la lógica core. El proyecto usa Maven (con wrapper), Spring Boot 4.2.0 y Java 25.

## Plan de construcción

El backlog tiene 28 tareas (T01–T28) en 8 fases. **Los IDs no siguen el orden de construcción:** el orden lo dan las dependencias (T11 antes que T10, T13 antes que T12, T28 antes que T17).

| Fase | Tareas | Resultado |
| --- | --- | --- |
| 0 – Setup | T01–T07 | Estructura base, Docker Compose, cuentas cloud (Neon, Upstash, CloudAMQP), Keycloak y conexión de la app a los servicios |
| 1 – Dominio | T08, T09, T11, T10 | Flyway, entidades Evento y Boleto, `POST /eventos` |
| 2 – Concurrencia | T13, T12, T14, T15 | Reserva con hold, consulta de eventos, `SKIP LOCKED` con índice único, expiración |
| 3 – Mensajería | T16, T28, T17, T18 | Solicitud de pago y outbox, publicador, consumo idempotente (incluye `GET /reservas/{id}`), notificación |
| 4 – Cache | T19 | Disponibilidad en Redis |
| 5 – Observabilidad y seguridad | T20, T21, T27 | Logs estructurados, acceso por rol, rate limit |
| 6 – Pruebas y documentación | T22, T23, T24 | Swagger, prueba de carga k6, README final y ADRs de infraestructura |
| 7 – CI/CD | T25, T26 | GitHub Actions y despliegue en Render |

Detalles a tener presentes:

- **`GET /reservas/{id}` (RF-10) se implementa dentro de T17**, no en T13.
- Las migraciones de Flyway se crean **una por tarea**, con la numeración prevista en el [diseño de base de datos](docs/04-database-design.md#7-migraciones) (`V1__crear_evento` … `V9__indice_pago_vencido`; T28 va antes que T17, así que sus números van en ese orden). La versión final se asigna al integrar cada tarea.
- T25 (CI) solo depende de T01: conviene adelantarlo para que `main` quede protegida cuanto antes.
- T24 (documentación) depende también de T26, porque los usuarios de demostración, la URL pública y las instrucciones de la nube solo existen tras el despliegue. Incluye dejar este README con instrucciones reales de ejecución local y en la nube, el enlace a Swagger UI, los usuarios de demostración y el aviso de arranque lento, y agregar al menos 3 ADRs de infraestructura (RabbitMQ vs Kafka, Flyway vs `ddl-auto`, Render + Neon vs AWS).

## Cómo trabajar en el proyecto

- **Una tarea del backlog = una rama = un PR.** El nombre de la rama sugerida está en el backlog. La rama parte de `origin/main`; `main` exige que el check de CI pase antes del merge.
- **Una subtarea = un commit**, con [Conventional Commits](https://www.conventionalcommits.org/) (`feat:`, `fix:`, `test:`, `refactor:`, `docs:`, `chore:`, `ci:`). Cada tarea se desglosa en `docs/tasks/<ID>.md`.
- **TDD** en las tareas de tipo Código. La columna "Pistas TDD" del backlog lista los casos incómodos a cubrir (concurrencia, reintentos, plazos, fallos de servicios externos). Las tareas de Infraestructura y Configuración se validan manualmente con su checklist.
- **El contrato manda.** [`docs/openapi.yaml`](docs/openapi.yaml) se escribió antes que el código y es la fuente de verdad: el código lo cumple, no lo define. Una prueba compara el OpenAPI generado con el escrito y las pruebas de integración validan cada respuesta contra su esquema.
- **El diseño evoluciona por escrito.** Un cambio de comportamiento se refleja en el mismo PR en spec, backlog y los diseños afectados; una decisión difícil de revertir lleva un ADR.
- **Secretos:** nunca se versionan (`.env*`, claves, `application-secrets.*` están en `.gitignore`); solo `.env.example`. Toda la configuración de servicios externos va por variables de entorno. La configuración del realm de Keycloak **sí** se guarda en el repositorio, porque Cloud-IAM Freemium no ofrece respaldo ni exportación.
- **Pruebas de concurrencia** con N hilos simultáneos (0 sobreventas): son la evidencia central del proyecto.

### Estructura del repositorio

```
.
├── README.md
├── docs/
│   ├── 01-spec.md               # qué debe hacer el sistema
│   ├── 02-backlog-tasks.md      # tareas T01–T28
│   ├── 03-system-design.md      # arquitectura, flujos, decisiones, trade-offs
│   ├── 04-database-design.md    # esquema, integridad, índices, migraciones
│   ├── 05-api-design.md         # contrato de la API y errores
│   ├── openapi.yaml             # contrato ejecutable de la API (OpenAPI 3.1)
│   ├── adr/                     # decisiones de arquitectura (0001–0018)
│   └── tasks/<ID>.md            # desglose en subtareas de cada tarea
├── src/                         # código de la aplicación
├── Dockerfile                   # imagen multi-stage
├── pom.xml
└── mvnw, mvnw.cmd               # wrapper de Maven
```

## Cómo ejecutar

Por ahora la aplicación arranca sin servicios externos y no tiene endpoints: cualquier ruta responde `404`. Escucha en el puerto 8080.

```bash
# Con JDK 25 (en Windows, .\mvnw.cmd)
./mvnw spring-boot:run

# O con Docker, sin JDK en la máquina
docker build -t ticket-sales .
docker run --rm -p 8080:8080 ticket-sales
```

Las instrucciones completas (local y nube) se escribirán en T24, cuando existan `docker-compose.yml` (T02), el perfil `local` y el despliegue (T26).

Lo que se prevé:

- **Local:** `docker compose up` levanta PostgreSQL, Redis, RabbitMQ y Keycloak; la app corre con el perfil `local` sin depender de cuentas cloud. Flyway aplica las migraciones al arrancar.
- **Nube:** el merge a `main` despliega en Render, conectado a Neon, Upstash, CloudAMQP y Cloud-IAM por variables de entorno. Render gratuito suspende el servicio tras 15 min sin tráfico y tarda cerca de un minuto en despertar.
- **Demo:** Swagger UI con varios compradores y un organizador, sin permisos de administración.

## Riesgos y preguntas abiertas

Resumen de la [sección 8 del diseño del sistema](docs/03-system-design.md#8-riesgos-y-preguntas-abiertas) y de lo pendiente en los otros documentos:

1. **Términos de Cloud-IAM:** ¿piden tarjeta o eliminan instancias inactivas? Verificar antes de registrarse.
2. **App suspendida:** el publicador y el consumidor tampoco corren mientras Render duerme. Conviene probar ese caso.
3. **Rate limit:** los valores (60/30 por minuto) son una propuesta inicial, no calculada a partir de las cuotas de los servicios.
4. **IP real** detrás del proxy de Render: falta decidir cómo obtenerla (T27).
5. **Compras repetidas:** nada impide pagar y volver a reservar; limitación aceptada.
6. **Contrato aún sin código:** [`docs/openapi.yaml`](docs/openapi.yaml) pasó el linter de Redocly (queda una advertencia por no declarar `info.license`) y la prueba en papel, pero nada lo cumple todavía; el desvío se vigila en T22.
7. **Índices por verificar** con `EXPLAIN ANALYZE` cuando haya datos (consulta del listado, A2).
8. **Usuario con ambos roles:** podría reservar boletos de su propio evento; la demo no crea usuarios con los dos roles (limitación aceptada).

## Fuera de alcance

Autenticación propia, interfaz de usuario final, pasarelas de pago reales, permisos granulares o panel de administración, butacas numeradas, que un organizador reserve o compre boletos, cancelación de reservas, microservicios o Kubernetes, reembolsos (solo se marca `requiere_reembolso`), reportes, analítica y multi-moneda/idioma.

## Mapa de la documentación

- [Especificación técnica](docs/01-spec.md) — requisitos, alcance y criterios de aceptación
- [Backlog de tareas](docs/02-backlog-tasks.md) — T01–T28 con dependencias, ramas y criterios
- [Diseño del sistema](docs/03-system-design.md) — arquitectura, flujos, decisiones y trade-offs
- [Diseño de base de datos](docs/04-database-design.md) — esquema, integridad, índices y migraciones
- [Diseño de la API](docs/05-api-design.md) — contrato, errores y convenciones
- [Contrato OpenAPI](docs/openapi.yaml) — contrato ejecutable, fuente de verdad de la API
- [Decisiones de arquitectura (ADRs)](docs/adr/) — 0001 a 0018
