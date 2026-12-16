# ADR-0007: Relacionar el boleto con su reserva mediante una clave foránea en el boleto

- **Estado:** Aceptada
- **Fecha:** 2026-12-11

## Contexto

Una reserva aparta uno o más boletos y el plazo (`expira_en`) vive en la reserva, no en el boleto. Para saber si un `hold` venció, y para liberar o vender los boletos de una reserva, el boleto debe poder llegar a ella.

Además, el [ADR-0001](0001-skip-locked-para-reservar-boletos.md) toma los boletos con `SELECT ... FOR UPDATE SKIP LOCKED`, que bloquea filas de la tabla `boleto`. La condición que decide si un boleto está libre u ocupado debe, por tanto, poder evaluarse sobre esa fila.

Los boletos cambian de dueño: si Ana no paga y su reserva vence, Bruno puede obtener los mismos boletos.

## Decisión

Una columna `boleto.reserva_id`, nula cuando el boleto está `disponible`, con una clave foránea compuesta `(reserva_id, evento_id)` hacia `reserva (id, evento_id)`.

- Al reservar, se asigna `reserva_id` y el estado pasa a `hold`. Si el boleto era de una reserva vencida, `reserva_id` se **sobrescribe**.
- Al liberar, `reserva_id` vuelve a ser nulo.
- La restricción `reserva_id` nulo si y solo si `estado = 'disponible'` impide combinaciones inválidas.
- La clave compuesta impide que un boleto de un evento quede en la reserva de otro.
- Toda actualización de boletos de una reserva filtra por `reserva_id`, nunca por evento, para no tocar los que otro comprador ya tomó.

## Alternativas consideradas

- **Tabla intermedia `reserva_boleto`:** conserva cada asignación, pero la información de "está ocupado" viviría en otra tabla. Si la fila de `boleto` bloqueada no cambia, PostgreSQL no vuelve a evaluar esa condición y dos transacciones podrían asignar el mismo boleto. Además, el historial no tiene uso: los boletos son intercambiables y la reserva conserva `cantidad`.
- **Sin relación (la reserva solo guarda la cantidad):** no se sabría qué boletos liberar o vender, ni si un `hold` venció.
- **Copiar `expira_en` en cada boleto:** evitaría consultar la reserva, pero el dato copiado puede desincronizarse (decidido en el [documento de diseño](../03-system-design.md#3-modelo-de-datos-y-estados)).

## Consecuencias

- Se gana: el estado que decide la concurrencia queda en la misma fila que se bloquea, y las consultas de disponibilidad son más simples.
- Se gana: si el pago de Ana llega tarde y Bruno ya tiene el boleto, `UPDATE boleto ... WHERE reserva_id = <Ana>` no modifica nada.
- Costo: no queda registro de qué boletos tuvo una reserva ya liberada. La reserva conserva `cantidad`, `evento_id` e `importe` (duplicados a propósito) para seguir explicándose.
- Costo: la clave foránea no crea índice, así que se agrega `ix_boleto_reserva`.
- Se revisaría si hubiera butacas numeradas o reembolsos parciales, donde sí importa saber **cuáles** boletos tuvo cada reserva.
- Pendiente de comprobar en la prueba de concurrencia: que la consulta que une `boleto` con `reserva` bloquee solo las filas de `boleto` (`FOR UPDATE OF boleto`).
