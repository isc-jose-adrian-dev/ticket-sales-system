# ADR-0010: Clave de idempotencia del pago, generada una sola vez

- **Estado:** Aceptada
- **Fecha:** 2026-12-14

## Contexto

El pago se procesa de forma asíncrona y la entrega de mensajes es "al menos una vez" ([ADR-0004](0004-transactional-outbox.md)). Un mismo mensaje puede llegar dos veces al consumidor: porque el publicador lo envió dos veces, porque RabbitMQ lo reentregó o porque dos instancias de la aplicación lo recibieron.

El caso más peligroso: el proveedor cobra bien, la aplicación se cae antes de guardar el resultado y el mensaje se reprocesa. Sin protección, el comprador paga dos veces, que es el segundo fallo que el diseño prioriza evitar, después de sobrevender.

## Decisión

Se genera una **clave de idempotencia (UUID) una sola vez**, al aceptar la solicitud de pago, en la misma transacción que pasa la reserva a `en_pago` y guarda el mensaje del outbox.

- La clave se guarda en `reserva.clave_idempotencia` **antes** de publicar y viaja en el mensaje.
- El consumidor la envía al proveedor en **cada intento**. Ante una clave ya vista, el proveedor devuelve el resultado original sin cobrar de nuevo.
- La base de datos tampoco registra una segunda venta: la transición `en_pago` a `pagada` es una actualización condicional ([ADR-0008](0008-actualizaciones-condicionales-con-plazo.md)) que modifica 0 filas la segunda vez.
- Las restricciones `uq_reserva_clave` (única) y `ck_reserva_pago_completo` (la clave y `pago_solicitado_en` nacen juntas) lo protegen desde el esquema.
- Solicitar el pago por segunda vez **no** genera una clave nueva: con la reserva en `en_pago`, la API responde `202` sin cambiar nada.

## Alternativas consideradas

- **Deduplicar por id de mensaje (tabla de mensajes procesados):** cubre el mismo mensaje recibido dos veces, pero el registro de "procesado" se guarda *después* del cobro. Si la aplicación cae entre ambos, el mensaje se reprocesa y se cobra de nuevo.
- **Comprobar solo el estado de la reserva antes de cobrar:** es *check-then-act*. Dos consumidores pueden leer `en_pago` a la vez, y tampoco cubre la caída entre el cobro y el guardado.
- **Clave enviada por el cliente (`Idempotency-Key`):** la protección contra un doble cobro no debe depender de que el cliente la mande bien.
- **Una clave nueva en cada intento:** el proveedor vería cada intento como un pago distinto. La clave solo protege si es siempre la misma.
- **Derivar la clave del id de la reserva:** funcionaría mientras haya un pago por reserva y ahorraría la columna. Se prefirió una clave propia para no atar la idempotencia al id de la reserva: si algún día se permitiera reintentar el pago, ese nuevo intento necesitaría una clave distinta con la misma reserva.

## Consecuencias

- Se gana: una reentrega, un reintento o dos instancias no pueden cobrar dos veces, ni siquiera si la aplicación cae justo después del cobro.
- Costo: una columna única más, y generar y guardar la clave antes de publicar.
- Dependencia: el proveedor debe respetar la clave. El proveedor simulado tiene que implementarlo; las pasarelas de pago reales suelen ofrecerlo.
- Se revisaría si el proveedor no ofreciera idempotencia: habría que consultar su estado antes de cobrar.

## Actualización (2026-12-22)

La respuesta a una segunda solicitud de pago depende además del plazo de `en_pago`; la regla vigente está en el [diseño de la API](../05-api-design.md#solicitar-el-pago-dos-veces-cierra-el-riesgo-2-del-diseño) ([ADR-0017](0017-estado-pago-sin-confirmar.md)).
