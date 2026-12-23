# ADR-0008: Cambiar el estado de una reserva con actualizaciones condicionales que incluyen el plazo

- **Estado:** Aceptada
- **Fecha:** 2026-12-11

## Contexto

Varios procesos pueden cambiar el estado de la misma reserva al mismo tiempo: el consumidor del pago, la tarea de expiración y las peticiones del comprador. Con el aislamiento `READ COMMITTED`, ambos pueden leer `en_pago` antes de que alguno escriba. Si cada uno hace `UPDATE reserva SET estado = ... WHERE id = ?`, gana el último, y puede quedar un cobro hecho con los boletos liberados para otra persona.

Además, el requisito RF-09 dice que, pasados 5 minutos, un éxito del proveedor ya no concreta la venta (ver [ADR-0003](0003-estado-en-pago-con-limite-propio.md)). El resultado debe depender del **plazo**, no de quién llegue primero.

## Decisión

Cada transición es una sola sentencia `UPDATE` cuyo `WHERE` incluye el **estado de origen** y la **condición de plazo**, y se revisa cuántas filas modificó. Si modificó 0, otro proceso llegó antes o el plazo ya pasó.

| Transición | Condición | Si modifica 0 filas |
| --- | --- | --- |
| `activa` a `en_pago` | Dentro de `expira_en` | No se acepta el pago (`409`) |
| `activa` a `expirada` | Pasado `expira_en` | No hacer nada |
| `en_pago` a `pagada` o `rechazada` | Dentro de los 5 minutos | Ver abajo |
| `en_pago` a `expirada` | Pasados los 5 minutos | No hacer nada |

- Las condiciones de plazo del consumidor y de la expiración se excluyen entre sí, por lo que el orden de llegada no importa.
- Un cobro exitoso fuera de plazo no se descarta: el consumidor marca la reserva como `requiere_reembolso`, tanto si sigue en `en_pago` como si ya está `expirada`.
- Se usa un único reloj, el de la base de datos, para comparar plazos.

Reglas de toda transacción que cambia estados:

1. Actualizar primero `reserva` y después `boleto`, para evitar deadlocks.
2. Al vender o pasar a `en_pago`, los boletos modificados deben ser igual a `cantidad`; si no, se deshace todo.
3. No llamar al proveedor de pagos dentro de una transacción.

## Alternativas consideradas

- **Leer y luego escribir:** es el problema descrito; gana el último.
- **Bloqueo pesimista (`SELECT ... FOR UPDATE` sobre la reserva):** también es correcto, pero exige leer, bloquear y volver a decidir en varios pasos, y deja a los demás esperando. La actualización condicional hace lo mismo en una sentencia: el segundo `UPDATE` espera el bloqueo de la fila, vuelve a evaluar su `WHERE` con el valor ya actualizado y no modifica nada.
- **Bloqueo optimista (columna `version`):** obliga a capturar la excepción y reintentar. No hay ediciones largas que lo justifiquen.
- **Subir el aislamiento (`REPEATABLE READ` o `SERIALIZABLE`):** convierte los conflictos en errores de serialización que hay que reintentar, para un problema que una condición en el `WHERE` ya resuelve.
- **Que el consumidor gane siempre:** contradice RF-09, porque un éxito tardío concretaría la venta.

## Consecuencias

- Se gana: el resultado es correcto sin importar el orden, y los bloqueos son de una sola fila y de corta duración.
- Se gana: queda cerrada la pregunta de en qué estado termina un `en_pago` sin respuesta: `expirada`.
- Costo: hay que programar y probar qué hacer cuando modifica 0 filas. Una venta cuyo éxito llega tarde exige un reembolso.
- Costo: `now()` devuelve el inicio de la transacción, no el instante actual; las transacciones deben ser cortas para que el plazo sea fiel.
- Se revisaría si una transición necesitara leer y decidir con datos de varias tablas, donde un bloqueo explícito sería más claro.

## Actualización (2026-12-14)

En la transición `activa` a `en_pago`, que la actualización modifique 0 filas **no distingue** una reserva que ya está en `en_pago` dentro de sus 5 minutos (un reintento, que responde `202`) de una que expiró, terminó o venció ese plazo (`409`). Tras modificar 0 filas se vuelve a leer la reserva para decidir. Ver el [diseño de la API](../05-api-design.md#solicitar-el-pago-dos-veces-cierra-el-riesgo-2-del-diseño).

Además, la transición `en_pago` a `expirada` pasa a ser `en_pago` a `pago_sin_confirmar`, y `pago_sin_confirmar` se resuelve a `requiere_reembolso` (el proveedor confirma el cobro) o a `expirada` (no hubo cobro), también con actualizaciones condicionales. El "estado en que termina un `en_pago` sin respuesta" ya no es `expirada`. Ver el [ADR-0017](0017-estado-pago-sin-confirmar.md).

El cobro tardío se marca `requiere_reembolso` desde `en_pago` o `pago_sin_confirmar`, nunca desde `expirada`, que ya es final.

La transición `en_pago` a `pago_sin_confirmar` la ejecutan la tarea de expiración, `POST /reservas` (antes de insertar, sobre la reserva vencida del comprador) y el consumidor del pago cuando recibe un mensaje fuera de plazo.
