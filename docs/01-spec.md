# Spec Técnico - Sistema de Reservas y Venta de Boletos (Portafolio)

*Fecha: 2026-12-02 · Última actualización: 2026-12-08*

## Resumen y objetivo

Sistema de reservas y venta de boletos para eventos, construido como proyecto central de portafolio técnico para búsqueda de empleo como desarrollador backend senior. El objetivo es demostrar, con código y despliegue reales, dominio práctico de conceptos que la experiencia previa no cubrió en producción: concurrencia real, mensajería asíncrona, cache, resiliencia, CI/CD y despliegue en la nube.

El alcance es deliberadamente acotado: no busca ser un producto de ticketing completo, sino demostrar que quien lo construyó toma decisiones de arquitectura justificadas y las ejecuta de principio a fin, desde el diseño hasta el despliegue.

## Usuarios y actores

| Actor | Descripción | Rol en Keycloak |
| --- | --- | --- |
| Organizador | Publica eventos y define los boletos disponibles | organizer |
| Comprador | Busca eventos y reserva/compra boletos | buyer |

## Alcance

Filtro 80/20 ya acordado: lo que aporta señal técnica ante un entrevistador senior entra, lo demás queda fuera.

### Incluye

- Un solo proyecto cohesivo (no varios pequeños)
- Catálogo de eventos con disponibilidad de boletos, expuesto con cache
- Reserva con control de concurrencia real (evitar sobreventa)
- Hold temporal con expiración automática
- Procesamiento asíncrono del pago vía RabbitMQ, con idempotencia
- Notificación simple tras confirmación
- Dos roles (organizador, comprador) resueltos vía Keycloak, sin RBAC propio
- Documentación de nivel senior: README, diagrama de arquitectura, ADRs
- TDD en la lógica core
- CI mínimo funcional (GitHub Actions)
- Despliegue visible (Render + Neon + CloudAMQP + Upstash + Keycloak en Cloud-IAM)

### No incluye

- Login/autenticación propia (se usa Keycloak)
- Interfaz de usuario final (solo API documentada con Swagger/OpenAPI)
- Integración real con pasarelas de pago (se simula el resultado)
- Roles y permisos granulares o panel de administración
- Microservicios o Kubernetes
- Reembolsos, reportes, analítica, multi-moneda/idioma
- Butacas numeradas o selección de asiento (la admisión es general)
- Cancelación de reservas por el comprador (el hold se libera al expirar)

## Requisitos funcionales

| ID | Requisito |
| --- | --- |
| RF-01 | El organizador puede crear un evento con nombre, fecha, venue, capacidad y precio; al crearlo se generan, en la misma transacción, tantos boletos como su capacidad |
| RF-02 | Cualquier visitante, sin autenticarse, puede consultar eventos disponibles y su disponibilidad de boletos |
| RF-03 | El comprador puede solicitar la reserva de uno o más boletos de un mismo evento, indicando la cantidad (de 1 a 3 por reserva) |
| RF-04 | El sistema crea una reserva con un hold temporal sobre los boletos, que dejan de estar disponibles para otros compradores. Es todo o nada: si no hay suficientes, no se aparta ninguno y la respuesta indica cuántos quedan |
| RF-05 | El hold expira automáticamente si no se solicita el pago dentro de 10 minutos (según el reloj del servidor), liberando el boleto |
| RF-06 | Una solicitud de pago aceptada a tiempo pasa el boleto a `en_pago` y se procesa de forma asíncrona vía cola de mensajes |
| RF-07 | Un mensaje de pago duplicado o reentregado no debe generar un segundo cobro ni una venta duplicada (idempotencia) |
| RF-08 | El comprador recibe una notificación (log/evento) al confirmarse su compra |
| RF-09 | Un boleto en `en_pago` sin respuesta del proveedor en 5 minutos se libera; un éxito posterior no concreta la venta y queda registrado como "requiere reembolso" |
| RF-10 | El comprador puede consultar el estado de su reserva y el resultado del pago |
| RF-11 | Un comprador solo puede tener una reserva en curso (`activa` sin vencer o `en_pago`) por evento |

## Requisitos no funcionales

| Categoría | Requisito | Criterio medible |
| --- | --- | --- |
| Concurrencia | Dos solicitudes simultáneas por el mismo boleto no deben poder reservarlo ambas | 0 sobreventas en prueba de concurrencia con N hilos simultáneos |
| Resiliencia | El sistema debe tolerar mensajes de pago duplicados o reentregados | Reintento de un mismo mensaje no genera doble cobro ni doble venta |
| Rendimiento | El endpoint de disponibilidad debe responder con baja latencia bajo carga | p95 < 300 ms en prueba de carga documentada (k6) con 1 evento, 500 boletos y 100 usuarios concurrentes, con el servicio ya activo |
| Observabilidad | Los eventos clave del flujo deben quedar registrados | Logs estructurados por cada hold, confirmación y expiración |
| Seguridad | Salvo la consulta de eventos, que es pública, los endpoints exigen un rol válido | 401 sin token válido; 403 con token válido sin el rol requerido; 404 ante una reserva ajena (se registra en logs) |
| Protección contra abuso | Limitar la frecuencia de peticiones para no agotar las cuotas gratuitas | 429 con cabecera `Retry-After` al superar 60 peticiones por minuto por IP en la consulta pública, o 30 por minuto por usuario en los endpoints autenticados; límites configurables por variable de entorno |
| Consistencia de la expiración | La disponibilidad no debe depender de que la tarea de expiración se haya ejecutado | Un boleto con hold vencido se muestra disponible y puede reservarse aunque la tarea no haya corrido |

## Arquitectura y stack técnico

La API (Spring Boot, monolito modular) corre en Render y se apoya en tres servicios administrados y gratuitos (Neon para PostgreSQL, Upstash para Redis, CloudAMQP para RabbitMQ) más Keycloak para autenticación y roles. Todo empaquetado con Docker.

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

El publicador, el consumidor y la tarea de expiración son parte de la misma aplicación; se muestran aparte porque se ejecutan por su cuenta.

### Autenticación y demo pública

- Keycloak corre en Docker en local y en Cloud-IAM (plan Freemium) en la nube, sujeto a revisar sus términos antes de registrarse.
- El plan Freemium no incluye respaldos ni exportación del realm: la configuración del realm usada en local se guarda en el repositorio.
- La demo publica varios usuarios de prueba `buyer` y uno `organizer`, sin permisos de administración.
- El plan gratuito de Render suspende el servicio tras 15 minutos sin tráfico y tarda alrededor de un minuto en despertar; el README debe advertirlo.

## Interfaz de la API

| Endpoint | Acceso | Respuestas principales |
| --- | --- | --- |
| `POST /eventos` | `organizer` | 201 |
| `GET /eventos` | Público | 200 |
| `POST /reservas` | `buyer` | 201; 400 si la cantidad no está entre 1 y 3; 409 si no alcanzan los boletos o ya hay una reserva en curso para el evento |
| `GET /reservas/{id}` | `buyer`, solo dueño | 200; 404 |
| `POST /reservas/{id}/pago` | `buyer`, solo dueño | 202; 404; 409 si la reserva expiró |

- La identidad del comprador se toma del token, nunca del cuerpo de la petición. `POST /reservas` recibe solo `eventoId` y `cantidad`.
- El pago es asíncrono: responde 202 con la ubicación de la reserva y el cliente consulta `GET /reservas/{id}` para conocer el resultado.
- Todos los endpoints pueden responder 429 al superar el límite de frecuencia. El límite reduce el abuso, pero no protege de un ataque distribuido (DDoS).

## Modelo de datos (alto nivel)

| Entidad | Atributos clave | Relación |
| --- | --- | --- |
| Evento | id, nombre, fecha, venue, capacidad, precio | Un evento tiene muchos boletos |
| Boleto | id, evento_id, estado (disponible / hold / en_pago / vendido), sin número de butaca | Pertenece a un evento |
| Reserva (Hold) | id, comprador_id, evento_id, estado (activa / en_pago / pagada / rechazada / expirada / requiere_reembolso), cantidad, expira_en, pago_solicitado_en, clave_idempotencia | Aparta uno o más boletos de un mismo evento; sus boletos comparten plazo y pago |
| Comprador | id, nombre, rol (Keycloak) | Tiene muchas reservas |
| Mensaje outbox | id, reserva_id, contenido, publicado_en | Pertenece a una reserva; se guarda en la misma transacción que el cambio a `en_pago` |

## Flujos principales

Si el comprador solicita el pago antes de que expire el hold, el boleto pasa a `en_pago` y se registra un mensaje "pago solicitado" que se publica en RabbitMQ. Un consumidor de la aplicación llama al proveedor de pagos (simulado) y registra el resultado. Cuenta el momento en que el servidor acepta la solicitud, no el momento en que se procesa.

```mermaid
stateDiagram-v2
    disponible --> hold: reserva
    hold --> disponible: pasan 10 min sin solicitar pago
    hold --> en_pago: solicita pago a tiempo
    en_pago --> vendido: pago exitoso
    en_pago --> disponible: pago rechazado o 5 min sin respuesta
```

### Expiración de reservas

La fuente de verdad es la fecha límite guardada en la reserva, no la ejecución de una tarea programada. La consulta de disponibilidad cuenta como disponibles los boletos en `hold` vencido, sin modificarlos. La operación de reserva puede tomarlos de forma atómica. La tarea programada solo pone al día los estados. El mismo principio aplica al límite de 5 minutos de `en_pago`.

### Control de concurrencia

- El control vive en la base de datos, no en candados de la aplicación (`synchronized`), para que funcione con más de una instancia.
- Los boletos se toman con `SELECT ... FOR UPDATE SKIP LOCKED` dentro de una transacción; si no se obtiene la cantidad pedida, no se aparta ninguno.
- La regla de una reserva en curso por comprador y evento se garantiza con un índice único parcial. Antes de insertar, en la misma transacción, se expira la reserva vencida del comprador y se liberan sus boletos.

### Idempotencia del pago

La clave de idempotencia se genera una sola vez al aceptar la solicitud de pago, se guarda antes de publicar el mensaje y se envía al proveedor en cada intento. Ante un reintento, el proveedor devuelve el resultado original sin volver a cobrar, y la aplicación no registra una segunda venta.

### Entrega de mensajes

- Transactional Outbox: el cambio a `en_pago` y el mensaje pendiente se guardan en la misma transacción. Un publicador periódico lo envía a RabbitMQ y lo marca como publicado solo tras la confirmación del broker.
- La entrega es "al menos una vez": puede haber duplicados y la clave de idempotencia los cubre.
- Antes de cobrar, el consumidor comprueba que la reserva siga en `en_pago` y dentro de sus 5 minutos. Si no, no cobra; consulta al proveedor por la clave y, si ya hubo un cobro, marca `requiere_reembolso`.
- Los fallos temporales se reintentan con pausa creciente, hasta 3 intentos, y después pasan a una Dead Letter Queue. Los mensajes mal formados van directo a ella.

### Cache de disponibilidad

- Patrón cache-aside en Redis para `GET /eventos`, con TTL de 30 segundos (configurable).
- Se invalida después del commit cuando cambia la disponibilidad. El vencimiento de un hold no invalida nada: el TTL limita ese atraso.
- Si Redis no responde (con un tiempo de espera corto), `GET /eventos` responde desde PostgreSQL.
- Las reservas deciden siempre contra PostgreSQL. Si falla la invalidación, la operación se considera exitosa y el error se registra en el log.

### Límite de peticiones

- El contador vive en la memoria de la aplicación, porque la demo corre en una sola instancia y así no consume cuota de Redis.
- Limitación aceptada: se pierde al reiniciar o suspenderse el servicio, y con varias instancias cada una contaría por separado (habría que moverlo a Redis).

## Criterios de aceptación

| Funcionalidad | Criterio de aceptación |
| --- | --- |
| Reserva con hold | Dado un boleto disponible, cuando el comprador lo solicita, entonces el boleto pasa a estado "hold" y no puede ser reservado por otro comprador |
| Expiración de hold | Dado un hold sin solicitud de pago, cuando pasan 10 minutos, entonces el boleto vuelve a estado "disponible" automáticamente |
| Pago a tiempo | Dada una solicitud de pago aceptada antes de que expire el hold, cuando pasa el minuto 10, entonces el boleto sigue en "en_pago" y no puede ser reservado por otro comprador |
| Pago sin respuesta | Dado un boleto en "en_pago", cuando pasan 5 minutos sin respuesta del proveedor, entonces vuelve a "disponible" |
| Pago idempotente | Dado un mensaje de pago recibido dos veces, cuando se procesa el segundo, entonces no se genera un segundo cobro ni una segunda venta |
| Reserva todo o nada | Dados 2 boletos disponibles, cuando un comprador solicita 3, entonces no se aparta ninguno y la respuesta indica que quedan 2 |
| Concurrencia | Dadas dos solicitudes simultáneas por el último boleto disponible, cuando ambas llegan al mismo tiempo, entonces solo una obtiene el hold |

## Infraestructura y despliegue

Para desarrollo local, un `docker-compose.yml` levanta PostgreSQL, Redis y RabbitMQ en contenedores (perfil `local`), evitando depender de las cuentas cloud durante el día a día. El esquema de base de datos se gestiona con migraciones versionadas (Flyway), nunca por generación automática del ORM (`ddl-auto`). Los endpoints quedan documentados de forma interactiva con OpenAPI/Swagger.

Pipeline de CI/CD, en orden:

1. El desarrollador crea una rama y abre un Pull Request
2. GitHub Actions ejecuta build y pruebas automáticamente
3. Si todo pasa, el PR puede integrarse a main (la rama `main` exige que el check de CI pase antes de permitir el merge)
4. El merge a main dispara el despliegue a Render (API)
5. La API en Render se conecta a Neon (PostgreSQL), Upstash (Redis) y CloudAMQP (RabbitMQ), y valida los tokens de Keycloak (Cloud-IAM), todo configurado por variables de entorno
