# ADR-0017: Estado `pago_sin_confirmar` para el pago que no respondió a tiempo

- **Estado:** Aceptada
- **Fecha:** 2026-12-14

## Contexto

Sin respuesta del proveedor en 5 minutos, el diseño liberaba los boletos y marcaba la reserva como `expirada` ([ADR-0003](0003-estado-en-pago-con-limite-propio.md), [ADR-0008](0008-actualizaciones-condicionales-con-plazo.md)). Pero un cobro exitoso que llega tarde debía marcar `requiere_reembolso` **desde `expirada`**. Así, un estado que parece final podía cambiar.

La prueba en papel del contrato OpenAPI lo mostró con un caso concreto: Ana solicita el pago a las 10:09:50 y el proveedor responde con éxito a las 10:15:30. Entre las 10:14:50 y las 10:15:30 su reserva se muestra `expirada`. Un cliente que consulta "hasta que el estado sea final" se detiene ahí, y Ana **nunca se entera de que le cobraron**.

Cada documento por separado era correcto; el contrato visto desde el cliente tenía un hueco.

## Decisión

Un estado nuevo de la reserva, **`pago_sin_confirmar`**: se solicitó el pago y el proveedor no respondió dentro de los 5 minutos. **No es final.**

| Transición | Cuándo |
| --- | --- |
| `en_pago` a `pago_sin_confirmar` | Pasados los 5 minutos sin respuesta (tarea de expiración; `GET /reservas/{id}` lo calcula al leer) |
| `pago_sin_confirmar` a `requiere_reembolso` | El proveedor confirma que sí cobró (se consulta por la clave de idempotencia) |
| `pago_sin_confirmar` a `expirada` | El proveedor informa que no hubo cobro |

- `expirada` pasa a ser **realmente final**. Los estados finales son `pagada`, `rechazada`, `expirada` y `requiere_reembolso`.
- Los boletos se liberan al pasar a `pago_sin_confirmar`, igual que antes con `expirada`, y la reserva **no cuenta como "en curso"**: el comprador puede reservar de nuevo.
- Para que el comprador pueda reservar de nuevo aunque la tarea de expiración no haya corrido, `POST /reservas` pasa su `en_pago` vencido a `pago_sin_confirmar` antes de insertar ([ADR-0002](0002-indice-unico-parcial-reserva-en-curso.md)): el índice único parcial incluye `en_pago` y no compara contra la hora.
- En el contrato, `venceEn` vale `null` en este estado: no hay un plazo que contar, se espera al proveedor.
- El estado **se guarda** en la base de datos, no solo se calcula al leer. Hace falta saber *cuándo se resolvió*; si fuera solo calculado, no habría dónde registrar que el proveedor ya contestó "no hubo cobro" y la reserva quedaría sin confirmar para siempre.
- Si el proveedor nunca responde (el mensaje terminó en la Dead Letter Queue, [ADR-0012](0012-reintentos-y-dead-letter-queue.md)), la reserva se queda en `pago_sin_confirmar` hasta que se reprocese. Es el estado honesto: no sabemos si se cobró.

## Alternativas consideradas

- **Documentar que `expirada` puede ser provisional:** no agrega estados, pero deja la finalidad en la documentación y no en el dato. Un cliente que no la lea repite el problema justo en el caso que cobra dinero.
- **Calcular `pago_sin_confirmar` solo al leer, sin guardarlo:** parece más barato, pero no tiene condición de salida: no hay forma de saber que el proveedor ya respondió que no hubo cobro.
- **Mostrar `en_pago` hasta que se resuelva:** contradice el límite propio de 5 minutos del ADR-0003 y mantendría la reserva "en curso" con los boletos ya liberados, bloqueando al comprador para reservar de nuevo.

## Consecuencias

- Se gana: la finalidad está en el dato. Un cliente que consulta hasta un estado final nunca se detiene antes de saber si le cobraron.
- Costo: un estado más (siete en total) en las restricciones `CHECK`, en las transiciones, en las pruebas y en el contrato, y el consumidor debe resolver también desde `pago_sin_confirmar`.
- Los reembolsos siguen fuera de alcance: `requiere_reembolso` queda registrado, no resuelto.
- Se revisaría si el proveedor respondiera de forma inmediata (se revisaría con el [ADR-0003](0003-estado-en-pago-con-limite-propio.md)).
