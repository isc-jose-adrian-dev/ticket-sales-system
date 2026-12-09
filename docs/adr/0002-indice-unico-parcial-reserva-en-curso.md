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
