# ADR-0002: Garantizar una reserva en curso por comprador y evento con un índice único parcial

- **Estado:** Aceptada
- **Fecha:** 2026-12-09

## Contexto

Un comprador solo puede tener una reserva en curso (`activa` sin vencer o `en_pago`) por evento. Si envía dos peticiones simultáneas, ambas comprueban que no tiene ninguna e insertan una: el mismo problema *check-then-act* del ADR-0001, pero aquí aún no existe ninguna fila que bloquear.

## Decisión

Un índice único parcial sobre `(comprador_id, evento_id)` limitado a las filas con estado `activa` o `en_pago`. La base de datos rechaza la segunda inserción, la transacción se deshace (los boletos quedan libres) y se responde `409`.

Un índice parcial no puede comparar contra la hora actual, así que una reserva vencida que la tarea aún no actualizó seguiría ocupando el índice. Por eso, dentro de la misma transacción y antes de insertar, se marca como `expirada` la reserva vencida del comprador y se liberan sus boletos.

## Alternativas consideradas

- **Consulta previa:** no ve la reserva no confirmada de la otra transacción.
- **Trigger:** se ejecuta dentro de cada transacción y tiene la misma limitación.
- **`SKIP LOCKED`:** bloquea filas existentes; no sirve cuando no hay ninguna.

## Consecuencias

- Se gana: la regla queda garantizada por la base de datos, sin depender del código.
- Costo: hay que expirar la reserva vencida antes de insertar.
- La prueba de concurrencia del ADR-0001 debe usar compradores distintos; con el mismo, esta regla los rechazaría y no se probaría la sobreventa.
- Limitación aceptada: nada impide pagar y volver a reservar.

## Actualización (2026-12-12)

El diseño de la API precisó la respuesta: antes de tomar boletos se busca la reserva en curso del comprador. Si la cantidad coincide, es un reintento y se devuelve esa reserva (`200`); si difiere, `409` con el id de la reserva existente. El índice sigue siendo la garantía final: si dos peticiones compiten, la que pierde repite la búsqueda y recibe la reserva ganadora. Ver el [ADR-0013](0013-reintento-de-reserva-con-clave-natural.md) y el [diseño de la API](../05-api-design.md#reintento-de-post-reservas).

## Actualización (2026-12-14)

Con el estado `pago_sin_confirmar` ([ADR-0017](0017-estado-pago-sin-confirmar.md)), un `en_pago` con más de 5 minutos sin respuesta ya no cuenta como reserva en curso, pero el índice sigue incluyéndolo hasta que alguien lo cambie de estado. Por eso, antes de insertar, `POST /reservas` pone al día la reserva vencida del comprador en cualquiera de los dos casos: `activa` pasada su fecha a `expirada`, y `en_pago` pasados 5 minutos a `pago_sin_confirmar` (liberando sus boletos). Sin esto, un comprador con una solicitud de pago sin respuesta recibiría `reserva_en_curso` si la tarea de expiración no hubiera corrido.
