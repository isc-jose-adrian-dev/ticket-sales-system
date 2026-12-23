# Spec Técnico - Sistema de Reservas y Venta de Boletos (Portafolio)

*Fecha: 2026-12-02 · Última actualización: 2026-12-22*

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
- Que un organizador reserve o compre boletos (los endpoints de compra exigen el rol `buyer`)

## Requisitos funcionales

| ID | Requisito |
| --- | --- |
| RF-01 | El organizador puede crear un evento con nombre, fecha, venue, capacidad y precio (en pesos mexicanos, MXN); al crearlo se generan, en la misma transacción, tantos boletos como su capacidad. La capacidad y el precio deben ser mayores que cero (no hay eventos gratuitos), y la capacidad no puede superar 1,000 boletos (límite por usar servicios gratuitos, configurable). La fecha debe ser posterior al momento de la creación |
| RF-02 | Cualquier visitante, sin autenticarse, puede consultar los eventos que aún no han pasado y su disponibilidad de boletos; un evento agotado se sigue mostrando, con disponibilidad 0. El listado se entrega por páginas, ordenado por fecha, y cualquier evento (incluso uno ya pasado) puede consultarse por su id |
| RF-03 | El comprador puede solicitar la reserva de uno o más boletos de un mismo evento, indicando la cantidad (de 1 a 3 por reserva); el evento debe existir y no haber pasado |
| RF-04 | El sistema crea una reserva con un hold temporal sobre los boletos, que dejan de estar disponibles para otros compradores. Es todo o nada: si no hay suficientes, no se aparta ninguno y la respuesta indica cuántos quedan |
| RF-05 | El hold expira automáticamente si no se solicita el pago dentro de 10 minutos (los plazos se miden con el reloj de la base de datos), liberando el boleto |
| RF-06 | Una solicitud de pago aceptada a tiempo pasa el boleto a `en_pago` y se procesa de forma asíncrona vía cola de mensajes. Solicitar de nuevo el pago de una reserva que está en `en_pago` y dentro de sus 5 minutos es seguro: responde igual y no repite nada |
| RF-07 | Un mensaje de pago duplicado o reentregado no debe generar un segundo cobro ni una venta duplicada (idempotencia) |
| RF-08 | El comprador recibe una notificación (log/evento) al confirmarse su compra |
| RF-09 | Un boleto en `en_pago` sin respuesta del proveedor en 5 minutos se libera; un éxito posterior no concreta la venta y queda registrado como "requiere reembolso". Mientras el proveedor no responde, la reserva queda en un estado no final (`pago_sin_confirmar`), para que el comprador no la dé por perdida |
| RF-10 | El comprador puede consultar el estado de su reserva y el resultado del pago |
| RF-11 | Un comprador solo puede tener una reserva en curso (`activa` o `en_pago`, ambas dentro de su plazo) por evento; una reserva con el plazo vencido deja de contar aunque la tarea de expiración no haya corrido. Repetir la misma solicitud (misma cantidad) devuelve la reserva existente, para que un reintento tras una respuesta perdida no deje al comprador sin su id; con otra cantidad se rechaza |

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
    Cliente["Cliente (Swagger UI)"] --> API["API Spring Boot<br/>(monolito modular)"]
    API --> PG[("PostgreSQL<br/>Neon")]
    API --> Redis[("Redis<br/>Upstash")]
    API --> MQ[("RabbitMQ<br/>CloudAMQP")]
    API --> KC["Keycloak<br/>roles y auth"]
```

El diagrama completo, la autenticación, la demo pública y las decisiones de diseño están en el [documento de diseño](03-system-design.md#2-arquitectura).

## Interfaz de la API

Seis endpoints: crear evento, consultar eventos (listado paginado) y consultar un evento (ambos públicos), crear reserva, consultar una reserva y solicitar su pago. Los accesos y las decisiones detrás de la interfaz están en el [documento de diseño](03-system-design.md#4-interfaz-de-la-api), y el contrato completo (campos, respuestas, validaciones y errores) en el [diseño de la API](05-api-design.md). El contrato ejecutable está en [`openapi.yaml`](openapi.yaml).

## Modelo de datos (alto nivel)

Entidades: Evento, Boleto, Reserva y mensaje del outbox; el comprador se identifica por su token y no es una entidad propia. Los atributos, las relaciones y los estados están en el [documento de diseño](03-system-design.md#3-modelo-de-datos-y-estados), y el esquema en el [diseño de base de datos](04-database-design.md).

## Flujos principales

Si el comprador solicita el pago antes de que expire el hold, el boleto pasa a `en_pago` y el pago se procesa de forma asíncrona. Si no, el hold expira y el boleto vuelve a estar disponible sin intervención manual. El detalle de los flujos y de las decisiones de concurrencia, mensajería, expiración, cache y límite de peticiones está en el [documento de diseño](03-system-design.md#5-flujos-principales); las decisiones más importantes tienen su [ADR](adr/).

## Criterios de aceptación

| Funcionalidad | Criterio de aceptación |
| --- | --- |
| Reserva con hold | Dado un boleto disponible, cuando el comprador lo solicita, entonces el boleto pasa a estado "hold" y no puede ser reservado por otro comprador |
| Expiración de hold | Dado un hold sin solicitud de pago, cuando pasan 10 minutos, entonces el boleto vuelve a estado "disponible" automáticamente |
| Pago a tiempo | Dada una solicitud de pago aceptada antes de que expire el hold, cuando pasa el minuto 10, entonces el boleto sigue en "en_pago" y no puede ser reservado por otro comprador |
| Pago sin respuesta | Dado un boleto en "en_pago", cuando pasan 5 minutos sin respuesta del proveedor, entonces vuelve a "disponible" |
| Pago sin confirmar | Dada una reserva en `en_pago` sin respuesta en 5 minutos, cuando el comprador la consulta, entonces ve `pago_sin_confirmar` (no final); si después el proveedor confirma el cobro, entonces ve `requiere_reembolso` |
| Pago idempotente | Dado un mensaje de pago recibido dos veces, cuando se procesa el segundo, entonces no se genera un segundo cobro ni una segunda venta |
| Reserva todo o nada | Dados 2 boletos disponibles, cuando un comprador solicita 3, entonces no se aparta ninguno y la respuesta indica que quedan 2 |
| Concurrencia | Dadas dos solicitudes simultáneas por el último boleto disponible, cuando ambas llegan al mismo tiempo, entonces solo una obtiene el hold |
| Reintento de reserva | Dado un comprador con una reserva en curso de 2 boletos, cuando repite la misma solicitud de 2, entonces recibe esa misma reserva y no se aparta ningún boleto más; si pide una cantidad distinta, entonces se rechaza |
| Reserva tras un pago sin respuesta | Dado un comprador con una reserva `en_pago` de más de 5 minutos sin respuesta y la tarea de expiración sin correr, cuando solicita una nueva reserva para el mismo evento, entonces se crea (la anterior pasa a `pago_sin_confirmar`) y no recibe `reserva_en_curso` |
| Pago solicitado dos veces | Dada una reserva en `en_pago` dentro de sus 5 minutos, cuando se solicita de nuevo el pago, entonces la respuesta es la misma que la primera vez y no se registra un segundo mensaje |

## Infraestructura y despliegue

Para desarrollo local, un `docker-compose.yml` levanta PostgreSQL, Redis, RabbitMQ y Keycloak en contenedores (perfil `local`), evitando depender de las cuentas cloud durante el día a día. El esquema de base de datos se gestiona con migraciones versionadas (Flyway), nunca por generación automática del ORM (`ddl-auto`). Los endpoints quedan documentados de forma interactiva con OpenAPI/Swagger.

Pipeline de CI/CD, en orden:

1. El desarrollador crea una rama y abre un Pull Request
2. GitHub Actions ejecuta build y pruebas automáticamente
3. Si todo pasa, el PR puede integrarse a main (la rama `main` exige que el check de CI pase antes de permitir el merge)
4. El merge a main dispara el despliegue a Render (API)
5. La API en Render se conecta a Neon (PostgreSQL), Upstash (Redis) y CloudAMQP (RabbitMQ), y valida los tokens de Keycloak (Cloud-IAM), todo configurado por variables de entorno
