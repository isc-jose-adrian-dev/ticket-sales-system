# Sistema de Reservas y Venta de Boletos

API REST de reservas y venta de boletos para eventos: control de concurrencia sin sobreventa, holds con expiración automática, procesamiento asíncrono e idempotente de pagos con RabbitMQ, cache con Redis y autenticación con Keycloak.

> **Estado: en desarrollo.** La especificación y el backlog están definidos; las funcionalidades descritas aquí son el alcance planificado. El avance se sigue en el [backlog](docs/02-backlog-tasks.md).

## Objetivo

Proyecto de portafolio backend para demostrar, con código y despliegue reales, el manejo de concurrencia, mensajería asíncrona, cache, resiliencia, CI/CD y despliegue en la nube. El alcance es deliberadamente acotado: no busca ser un producto de ticketing completo.

## Funcionalidades planificadas

1. El organizador crea eventos (nombre, fecha, venue, capacidad y precio); el sistema genera sus boletos según la capacidad, con admisión general.
2. Cualquier visitante, sin autenticarse, consulta los eventos y su disponibilidad.
3. El comprador reserva de 1 a 3 boletos de un evento:
   - Se apartan todos o ninguno; si no alcanzan, se indica cuántos quedan.
   - El apartado dura 10 minutos; si no se solicita el pago, los boletos se liberan.
   - Cada comprador puede tener una sola reserva en curso por evento.
4. El pago se procesa de forma asíncrona y el comprador consulta el resultado en su reserva:
   - Los reintentos no generan cobros ni ventas duplicadas.
   - Sin respuesta del proveedor en 5 minutos, los boletos se liberan; un cobro exitoso posterior queda marcado como "requiere reembolso".
5. Al confirmarse la compra, se registra una notificación (log/evento).

El detalle está en la [especificación técnica](docs/01-spec.md).

## Objetivos de calidad

| Categoría | Criterio medible |
| --- | --- |
| Concurrencia | 0 sobreventas en prueba con N hilos simultáneos |
| Resiliencia | Reprocesar un mismo mensaje de pago no genera doble cobro ni doble venta |
| Rendimiento | p95 < 300 ms en el endpoint de disponibilidad, en prueba de carga con k6 (1 evento, 500 boletos, 100 usuarios concurrentes, servicio ya activo) |
| Observabilidad | Logs estructurados por cada hold, confirmación y expiración |
| Seguridad | 401 sin token válido; 403 sin el rol requerido; 404 ante una reserva ajena |
| Protección contra abuso | 429 al superar 60 peticiones por minuto por IP (consulta pública) o 30 por minuto por usuario (endpoints autenticados) |
| Expiración consistente | Un boleto con hold vencido aparece disponible y puede reservarse aunque la tarea de expiración no haya corrido |

## Stack

| Componente | Local | Producción |
| --- | --- | --- |
| API (Java + Spring Boot, monolito modular) | Perfil `local` | Render |
| PostgreSQL (migraciones con Flyway) | Docker Compose | Neon |
| Redis (cache) | Docker Compose | Upstash |
| RabbitMQ (mensajería) | Docker Compose | CloudAMQP |
| Autenticación y roles (Keycloak) | Docker | Cloud-IAM |

Además: Docker, OpenAPI/Swagger, GitHub Actions y TDD en la lógica core.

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

Es un monolito modular: el publicador, el consumidor y la tarea de expiración forman parte de la misma aplicación y se muestran aparte porque se ejecutan por su cuenta.

## Flujo de compra

Estados de un boleto:

```mermaid
stateDiagram-v2
    disponible --> hold: reserva
    hold --> disponible: 10 min sin solicitar pago
    hold --> en_pago: solicita pago a tiempo
    en_pago --> vendido: pago exitoso
    en_pago --> disponible: rechazado o 5 min sin respuesta
```

El pago es simulado: no hay integración con pasarelas reales.

## Roles

| Actor | Rol en Keycloak | Qué hace |
| --- | --- | --- |
| Visitante | Sin autenticación | Consulta eventos y disponibilidad |
| Organizador | `organizer` | Publica eventos y define su capacidad |
| Comprador | `buyer` | Reserva, paga y consulta sus reservas |

## Decisiones de diseño

| Problema | Decisión | Costo aceptado |
| --- | --- | --- |
| Sobreventa | `SELECT ... FOR UPDATE SKIP LOCKED` en PostgreSQL, en lugar de candados en la aplicación | Puede rechazar una reserva que un reintento sí lograría |
| Dos reservas simultáneas del mismo comprador | Índice único parcial | Hay que expirar la reserva vencida antes de insertar |
| Pago solicitado al límite del plazo | Estado `en_pago` con su propio límite de 5 minutos | Los boletos pueden quedar apartados más tiempo |
| Cobros y ventas duplicados | Clave de idempotencia | Guardarla y enviarla en cada intento |
| Guardar en la base y publicar en la cola | Transactional Outbox | Una tabla y un proceso adicionales |
| Mensajes que no se pueden procesar | Hasta 3 intentos y Dead Letter Queue | Hay que revisar esa cola |
| Muchas consultas de disponibilidad | Cache en Redis con TTL de 30 s | El conteo puede estar algo atrasado |
| Abuso de la API | Rate limit en memoria | Solo sirve con una instancia y se reinicia con la aplicación |

## Roadmap

- [ ] **Fase 0 – Setup:** estructura base, Docker Compose, servicios cloud y Keycloak
- [ ] **Fase 1 – Dominio:** Flyway, eventos y boletos
- [ ] **Fase 2 – Concurrencia:** reserva con hold, consulta de disponibilidad, bloqueo y expiración
- [ ] **Fase 3 – Mensajería:** outbox, consumo idempotente y notificación
- [ ] **Fase 4 – Cache:** disponibilidad en Redis
- [ ] **Fase 5 – Observabilidad y seguridad:** logs estructurados, acceso por rol y rate limit
- [ ] **Fase 6 – Pruebas y documentación:** Swagger, k6, ADRs
- [ ] **Fase 7 – CI/CD:** GitHub Actions y despliegue en Render

## Cómo ejecutar

Pendiente: las instrucciones para ejecución local y en la nube, junto con el enlace a Swagger UI, se agregarán conforme avance la implementación.

## Fuera de alcance

Autenticación propia, interfaz de usuario final, pasarelas de pago reales, permisos granulares o panel de administración, butacas numeradas, cancelación de reservas, microservicios o Kubernetes, reembolsos, reportes, analítica y multi-moneda/idioma.

## Documentación

- [Especificación técnica](docs/01-spec.md)
- [Diseño del sistema](docs/03-system-design.md)
- [Diseño de base de datos](docs/04-database-design.md)
- [Decisiones de arquitectura (ADRs)](docs/adr/)
- [Backlog de tareas](docs/02-backlog-tasks.md)
