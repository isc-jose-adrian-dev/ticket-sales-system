# ADR-0016: Los montos viajan como número decimal con dos decimales, en MXN

- **Estado:** Aceptada
- **Fecha:** 2026-12-14

## Contexto

Hay que decidir cómo se representan `precio` e `importe` en el JSON. Es difícil de revertir: cambiar el tipo de un campo después rompe a los clientes.

La base de datos ya decidió usar `NUMERIC` (en Java, `BigDecimal`) y descartó el punto flotante, por impreciso, y los enteros en centavos, "por el riesgo de olvidar la conversión".

## Decisión

Los montos son un **número decimal con exactamente dos decimales y notación plana** (`750.00`), siempre en **pesos mexicanos (MXN)**.

- **El servidor calcula el `importe`** de la reserva (cantidad × precio del evento); el cliente nunca lo envía.
- Una entrada con más de dos decimales, o fuera del rango del precio, responde `400`.
- La moneda se documenta en la descripción de la API, **sin un campo `moneda`**: agregar un campo después es un cambio compatible.

El criterio es el mismo de la base de datos: no exigirle al cliente una conversión que puede olvidar. Con un número decimal, el cliente lee y muestra el valor tal cual.

## Alternativas consideradas

- **Cadena decimal (`"750.00"`):** ningún cliente la interpreta como punto flotante, pero obliga a convertirla para mostrarla u operar con ella.
- **Entero en unidades menores (`75000` centavos):** elimina los decimales, pero obliga a convertir en ambos extremos y un `75000` sin contexto se lee como 75,000 pesos.
- **Punto flotante:** descartado desde la base de datos.
- **Un campo `moneda`:** no hace falta con una sola moneda, y se puede agregar sin romper a nadie.

## Consecuencias

- Se gana: ninguna conversión que olvidar en el cliente.
- Costo: un cliente que interprete el número como `double` (JavaScript) puede perder exactitud **si hace aritmética con él**. Se mitiga porque el servidor calcula todos los totales; los montos son para mostrar, no para calcular.
- Hay que forzar la serialización: `BigDecimal` en Jackson puede escribirse como `1E+3` si la escala es negativa, así que se fuerza la escala 2 y la notación plana, y se prueba (T10 y T13).
- Se revisaría si un cliente necesitara hacer aritmética con los montos, o si se agregara otra moneda.
