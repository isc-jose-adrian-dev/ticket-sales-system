# ADR-0018: Módulos de negocio del monolito y dependencias en un solo sentido

- **Estado:** Aceptada
- **Fecha:** 2026-12-17

## Contexto

El monolito modular ([diseño del sistema](../03-system-design.md#2-arquitectura)) es una sola aplicación y un solo jar. Antes de escribir lógica hay que decidir dónde va cada cosa y quién puede usar a quién: con un solo jar el compilador no impide ningún `import`, así que las fronteras dependen de la decisión y de la disciplina.

Dos hechos del diseño obligan a decidir con cuidado:

- Los boletos cambian de estado casi siempre junto con su reserva y en la misma transacción ([diseño de base de datos, sección 6](../04-database-design.md#6-concurrencia-y-transacciones)).
- Los módulos se necesitan en ambos sentidos: reservar exige conocer el evento, y listar eventos exige contar boletos; solicitar el pago exige guardar el mensaje del outbox, y el consumidor del pago cambia el estado de la reserva.

## Decisión

Cuatro módulos de negocio, organizados por funcionalidad y no por capa técnica: `event`, `reservation` (incluye el boleto), `payment` (incluye el outbox, el consumidor y la notificación) y `shared` (sin lógica de negocio).

- **Un solo sentido:** `payment` → `reservation` → `event`. Todos pueden usar `shared`; `shared` no usa a ninguno. No se permiten ciclos.
- **Llamadas en sentido contrario:** quien necesita algo declara una interfaz en su capa `application` y el otro módulo la implementa. La llamada va en un sentido y la dependencia en el código, en el otro. `event` declara lo que necesita de los boletos; `reservation` declara el aviso de "pago solicitado".
- **Por dentro:** `domain`, `application` e `infrastructure`, con las dependencias apuntando hacia el dominio. Un módulo se usa solo por su capa `application`.
- **Nombres:** el código va en inglés; el contrato en español (tablas, rutas, campos, estados) lo definen los documentos de diseño y el código lo traduce en los bordes.

El mapa de módulos y sus reglas viven en el `package-info.java` del paquete base (`com.development.ticket_sales`); este ADR guarda el porqué.

## Alternativas consideradas

- **Paquetes por capa técnica** (`controller`, `service`, `repository`): las fronteras del dominio no se ven y un cambio de negocio toca todas las carpetas.
- **Módulo `ticket` propio:** cada transición de estado cruzaría dos módulos y habría dos sitios con reglas de estado.
- **Boletos dentro de `event`:** `event` tendría que conocer los plazos y estados de la reserva.
- **Outbox en `shared`:** `reservation` lo usaría sin interfaz, pero `shared` pasaría a contener un concepto de negocio (el pago) y dejaría de cumplir su criterio de entrada.
- **Un módulo Maven por módulo:** el compilador vigilaría las fronteras, pero con una sola persona y una sola aplicación es ceremonia que no se paga todavía.
- **Spring Modulith o ArchUnit desde ahora:** aún no hay clases que vigilar.

## Consecuencias

- Se gana: ciclos imposibles por diseño, cada regla de estado en un solo módulo y módulos que se pueden entender y probar por separado.
- Costo: las fronteras son una convención que el compilador no vigila; hay interfaces adicionales; y los nombres en inglés del código se traducen al contrato en español en los adaptadores.
- Se revisaría si una frontera se rompe en una revisión de código (se añade ArchUnit o Spring Modulith, a valorar con las primeras clases), o si aparece un segundo tipo de mensaje en el outbox, que justificaría moverlo a `shared`.
