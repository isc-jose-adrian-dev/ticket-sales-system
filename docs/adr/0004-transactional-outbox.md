# ADR-0004: Publicar los mensajes de pago con Transactional Outbox

- **Estado:** Aceptada
- **Fecha:** 2026-12-09

## Contexto

Al solicitar el pago, la API debe cambiar la reserva a `en_pago` en PostgreSQL y publicar un mensaje en RabbitMQ. Son dos sistemas sin transacción común (*dual write*):

- Guardar y luego publicar: si RabbitMQ falla, la reserva queda en `en_pago` y nadie la procesa; el comprador pierde sus boletos por una falla nuestra.
- Publicar y luego guardar: se puede cobrar algo que figura como no pagado.

## Decisión

Transactional Outbox: el cambio de estado y el mensaje pendiente se guardan en la **misma transacción**. Un publicador periódico lo envía a RabbitMQ y lo marca como publicado solo después de la confirmación del broker.

- La entrega es "al menos una vez": si la aplicación cae entre publicar y marcar, el mensaje se publica dos veces. La clave de idempotencia del pago lo cubre.
- Con varias instancias, el publicador toma las filas con `SKIP LOCKED`.
- Los fallos temporales del consumidor tienen hasta 3 intentos con pausa creciente (ver [ADR-0012](0012-reintentos-y-dead-letter-queue.md)) y después pasan a una Dead Letter Queue; los mensajes mal formados van directo a ella.

## Alternativas consideradas

- **Publicar directamente tras guardar:** pierde mensajes si el broker falla.
- **Publicar antes de guardar:** puede cobrar sin registro.
- **Reintentar siempre:** un mensaje dañado se repetiría sin fin.

## Consecuencias

- Se gana: no se pierde ningún pago solicitado, aunque RabbitMQ esté caído un rato.
- Costo: una tabla y un proceso más, y unos segundos de demora.
- Se revisaría si perder un mensaje no tuviera consecuencias.
