# ADR-0013: Reintento de `POST /reservas` con clave natural (comprador, evento)

- **Estado:** Aceptada
- **Fecha:** 2026-12-14

## Contexto

El servidor crea la reserva, pero la respuesta `201` se pierde en la red. El cliente, sin saber si llegó, repite la petición. Con el [ADR-0002](0002-indice-unico-parcial-reserva-en-curso.md), el índice único rechaza el segundo intento con `409` y el comprador se queda con una reserva cuyo id nunca recibió: no puede pagarla ni consultarla hasta que expire.

Además, "mismo comprador y mismo evento" no garantiza que sea el mismo intento: el segundo `POST` podría pedir otra cantidad.

## Decisión

La pareja **(comprador, evento)** funciona como clave natural de idempotencia. Si el comprador ya tiene una reserva en curso para ese evento:

- **Misma cantidad:** es un reintento. Responde `200` con la reserva existente, con el mismo cuerpo y el mismo `Location` que la primera vez. La primera vez responde `201`.
- **Distinta cantidad:** la intención cambió. Responde `409` (`reserva_en_curso`) con el id de la reserva existente, para que el cliente pueda pagarla o esperar a que expire.

La reserva en curso se busca **antes** de tomar boletos. Si fuera después, un reintento cuando quedan menos boletos que `cantidad` (porque la reserva original ya los apartó) recibiría `409` de "no alcanzan" en lugar de su reserva.

Si dos peticiones del mismo comprador compiten, el índice rechaza a la segunda; esa transacción se deshace y repite la búsqueda, que ahora encuentra la reserva ganadora. El índice del ADR-0002 sigue siendo la garantía final.

## Alternativas consideradas

- **Header `Idempotency-Key` enviado por el cliente:** es la solución estándar y más exacta, pero exige guardar claves, definir su vigencia y manejar su concurrencia. La clave natural ya existe en el modelo y cubre el caso con menos piezas.
- **Responder siempre `409`:** el comprador queda atrapado, sin su id, hasta que expire el hold.
- **Devolver la reserva existente sin comparar la cantidad:** si el cliente pidió 3 y recibe una reserva de 2, creerá que su petición se cumplió.
- **`201` también en el reintento:** da al cliente un solo camino de éxito, pero `201` significa que algo se creó y aquí no se creó nada.

## Consecuencias

- Se gana: un reintento tras una respuesta perdida es seguro y no deja al comprador sin su id.
- Costo: el cliente debe tratar `200` y `201` como éxito y leer el id del cuerpo.
- Costo: no se distingue un reintento de una segunda petición deliberada con la misma cantidad, pero ambos producen el mismo efecto: el comprador ya tiene esa reserva.
- Hay que probar la carrera entre dos peticiones del mismo comprador (T14).
- Se revisaría si se permitieran varias reservas en curso por evento: la pareja dejaría de identificar una reserva.
