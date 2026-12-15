# ADR-0012: Reintentos limitados y Dead Letter Queue para los mensajes de pago

- **Estado:** Aceptada
- **Fecha:** 2026-12-14

## Contexto

El consumidor de pagos puede fallar de dos maneras distintas:

- **Fallos temporales:** el proveedor no responde, hay un corte de red o la base de datos tarda. Reintentar suele resolverlo.
- **Fallos permanentes:** el mensaje está mal formado o apunta a una reserva que no existe. Reintentar nunca lo arregla.

Reintentar siempre repite sin fin un mensaje dañado y puede saturar a un proveedor caído. No reintentar pierde un pago por una falla de unos segundos. Esto complementa la entrega del [ADR-0004](0004-transactional-outbox.md).

## Decisión

- **Fallos temporales:** hasta **3 intentos** con pausa creciente. Si todos fallan, el mensaje pasa a una **Dead Letter Queue** (DLQ).
- **Mensajes mal formados:** directo a la DLQ, sin reintentos.
- Las pausas crecientes deben sumar **bastante menos de 5 minutos**: el consumidor solo cobra dentro del plazo de `en_pago`, así que un mensaje que llegue tarde ya no se cobra.
- El reproceso de la DLQ es **manual** (con las herramientas de RabbitMQ); no se construye un endpoint ni una pantalla para ello.

### Qué pasa con la reserva cuando su mensaje llega a la DLQ

Nadie la procesó, así que la reserva sigue en `en_pago` hasta que pasan 5 minutos y se vuelve `pago_sin_confirmar`, con sus boletos liberados ([ADR-0003](0003-estado-en-pago-con-limite-propio.md), [ADR-0008](0008-actualizaciones-condicionales-con-plazo.md), [ADR-0017](0017-estado-pago-sin-confirmar.md)). Se queda ahí, a la vista del comprador, hasta que alguien reprocese el mensaje de la DLQ. De ahí hay dos casos:

- **El proveedor nunca llegó a cobrar:** no hay daño. Al reprocesar, la reserva pasa a `expirada`.
- **El proveedor cobró y el resultado no se guardó:** existe un cobro sin venta. Reprocesar el mensaje de la DLQ es seguro ([ADR-0010](0010-clave-de-idempotencia-del-pago.md)), y como la reserva ya pasó su plazo, el consumidor no cobra: consulta al proveedor por la clave y la marca `requiere_reembolso`.

## Alternativas consideradas

- **Reintentar siempre:** un mensaje dañado se repetiría sin fin.
- **No reintentar:** una falla de unos segundos costaría un pago.
- **Reintentar de inmediato y sin pausa:** golpea al proveedor justo cuando está caído.
- **Descartar el mensaje al agotar los intentos:** el fallo desaparece sin dejar rastro. La DLQ conserva el mensaje para revisarlo.

## Consecuencias

- Se gana: un mensaje dañado no bloquea la cola, y una falla breve no pierde un pago.
- Costo: alguien debe revisar la DLQ. Las alertas quedan fuera del alcance.
- Mientras nadie reprocese el mensaje, el comprador ve su reserva en `pago_sin_confirmar`: es un estado honesto (no se sabe si se cobró), no un error.
- Se revisaría si las fallas del proveedor duraran más que los reintentos.
