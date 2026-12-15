# ADR-0003: Estado `en_pago` con límite de tiempo propio

- **Estado:** Aceptada
- **Fecha:** 2026-12-09

## Contexto

El hold dura 10 minutos. Si el comprador solicita el pago en el minuto 9:59 y el cobro se procesa de forma asíncrona, la expiración liberaría el boleto mientras el cobro sigue en curso: se cobraría a alguien que ya no tiene boletos, o a otra persona que los tomó.

## Decisión

- Una solicitud de pago aceptada **antes** de que venza el hold pasa la reserva y sus boletos a `en_pago`. Cuenta el momento en que el servidor acepta la solicitud, con el reloj de la base de datos (el único que se usa para los plazos).
- La expiración de 10 minutos no afecta a `en_pago`, que tiene su propio límite de 5 minutos.
- Sin respuesta del proveedor en 5 minutos, los boletos se liberan. Un cobro exitoso posterior no concreta la venta y la reserva queda como `requiere_reembolso`.
- Antes de cobrar, el consumidor comprueba que la reserva siga en `en_pago` y dentro de su plazo.

## Alternativas consideradas

- **Expirar siempre a los 10 minutos:** puede cobrar boletos ya liberados.
- **Sin límite en `en_pago`:** si el proveedor nunca responde, el boleto quedaría bloqueado para siempre.
- **Esperar el cobro dentro de la petición:** ata la API a la lentitud del proveedor.

## Consecuencias

- Se gana: no se libera un boleto con un cobro en curso.
- Costo: un boleto puede estar apartado hasta unos 15 minutos y hay un estado más que probar.
- Los reembolsos están fuera de alcance: el caso queda marcado y registrado, no resuelto.
- Se revisaría si el proveedor respondiera de forma inmediata.

## Actualización (2026-12-14)

Sin respuesta en 5 minutos, la reserva ya no pasa a `expirada`: pasa a `pago_sin_confirmar`, un estado no final que se resuelve después a `requiere_reembolso` o a `expirada`. Ver el [ADR-0017](0017-estado-pago-sin-confirmar.md).
