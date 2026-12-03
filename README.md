# Sistema de Reservas y Venta de Boletos

API REST de reservas y venta de boletos para eventos: control de concurrencia sin sobreventa, holds con expiración automática, confirmación asíncrona e idempotente con RabbitMQ, cache con Redis y autenticación con Keycloak.

> **Estado: en desarrollo.** La especificación y el backlog están definidos; las funcionalidades descritas aquí son el alcance planificado. El avance se sigue en el [backlog](docs/02-backlog-tasks.md).

## Objetivo

Proyecto de portafolio backend para demostrar, con código y despliegue reales, el manejo de concurrencia, mensajería asíncrona, cache, resiliencia, CI/CD y despliegue en la nube. El alcance es deliberadamente acotado: no busca ser un producto de ticketing completo.

## Funcionalidades planificadas

| ID | Funcionalidad |
| --- | --- |
| RF-01 | El organizador crea eventos con nombre, fecha, venue, capacidad y precio |
| RF-02 | El comprador consulta eventos y su disponibilidad de boletos |
| RF-03 | El comprador solicita la reserva de uno o más boletos |
| RF-04 | Un hold temporal bloquea los boletos para otros compradores |
| RF-05 | El hold expira a los 10 minutos sin confirmación de pago y libera el boleto |
| RF-06 | La confirmación de pago se procesa de forma asíncrona por cola de mensajes |
| RF-07 | Un evento de confirmación duplicado no genera una venta duplicada |
| RF-08 | El comprador recibe una notificación (log/evento) al confirmarse la compra |

## Objetivos de calidad

| Categoría | Criterio medible |
| --- | --- |
| Concurrencia | 0 sobreventas en prueba con N hilos simultáneos |
| Resiliencia | Reintentar un mismo evento no genera doble venta |
| Rendimiento | p95 < 300 ms en el endpoint de disponibilidad (prueba de carga con k6) |
| Observabilidad | Logs estructurados por cada hold, confirmación y expiración |
| Seguridad | 403 sin token o sin el rol correcto |

## Stack

| Componente | Local | Producción |
| --- | --- | --- |
| API (Java + Spring Boot, monolito modular) | Perfil `local` | Render |
| PostgreSQL (migraciones con Flyway) | Docker Compose | Neon |
| Redis (cache) | Docker Compose | Upstash |
| RabbitMQ (mensajería) | Docker Compose | CloudAMQP |
| Autenticación y roles | Keycloak | Keycloak |

Además: Docker, OpenAPI/Swagger, GitHub Actions y TDD en la lógica core.

## Arquitectura

```mermaid
flowchart TD
    Cliente["Cliente (Swagger UI)"] --> API["API Spring Boot<br/>(monolito modular)"]
    API --> PG[("PostgreSQL")]
    API --> Redis[("Redis")]
    API --> MQ[("RabbitMQ")]
    API --> KC["Keycloak<br/>roles y auth"]
```

## Flujo de compra

```mermaid
flowchart LR
    A["Solicita reserva"] --> B["Crea hold temporal"]
    B --> C{"¿Pago a tiempo?"}
    C -->|sí| D["Publica evento en RabbitMQ"]
    D --> E["Vende el boleto"]
    C -->|no| F["Libera el boleto"]
```

El pago es simulado: no hay integración con pasarelas reales.

## Roles

| Actor | Rol en Keycloak | Qué hace |
| --- | --- | --- |
| Organizador | `organizer` | Publica eventos y define los boletos disponibles |
| Comprador | `buyer` | Busca eventos y reserva/compra boletos |

## Roadmap

- [ ] **Fase 0 – Setup:** estructura base, Docker Compose, servicios cloud y Keycloak
- [ ] **Fase 1 – Dominio:** Flyway, eventos y boletos
- [ ] **Fase 2 – Concurrencia:** reserva con hold, bloqueo y expiración
- [ ] **Fase 3 – Mensajería:** publicación, consumo idempotente y notificación
- [ ] **Fase 4 – Cache:** disponibilidad en Redis
- [ ] **Fase 5 – Observabilidad y seguridad:** logs estructurados y acceso por rol
- [ ] **Fase 6 – Pruebas y documentación:** Swagger, k6, ADRs
- [ ] **Fase 7 – CI/CD:** GitHub Actions y despliegue en Render

## Cómo ejecutar

Pendiente: las instrucciones para ejecución local y en la nube, junto con el enlace a Swagger UI, se agregarán conforme avance la implementación.

## Fuera de alcance

Autenticación propia, interfaz de usuario final, pasarelas de pago reales, permisos granulares o panel de administración, microservicios o Kubernetes, reembolsos, reportes, analítica y multi-moneda/idioma.

## Documentación

- [Especificación técnica](docs/01-spec.md)
- [Backlog de tareas](docs/02-backlog-tasks.md)
