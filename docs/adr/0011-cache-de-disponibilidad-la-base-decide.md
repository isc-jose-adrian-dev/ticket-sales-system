# ADR-0011: Cache de disponibilidad en Redis; el cache muestra y la base de datos decide

- **Estado:** Aceptada
- **Fecha:** 2026-12-14

## Contexto

`GET /eventos` es público y es la consulta más frecuente del sistema. Debe responder con p95 menor a 300 ms con 100 usuarios concurrentes y, además, la demo corre sobre servicios gratuitos con cuotas. Cada consulta calcula la disponibilidad contando boletos, lo que es caro si se repite en cada petición.

El riesgo del cache es mostrar un dato atrasado, y que alguien decida una reserva con él.

## Decisión

Cache-aside en Redis para el listado de eventos, con estas reglas:

- **La base de datos decide, el cache muestra.** Las reservas nunca consultan Redis: la disponibilidad que devuelve el cache es informativa.
- **TTL de 30 segundos**, configurable. Con 100 consultas por segundo y una entrada en cache, hay unas 2 consultas por minuto a la base. Subirlo a 5 minutos ahorra muy poco más y empeora mucho el dato.
- **Se invalida después del commit** de la operación que cambia la disponibilidad. El vencimiento de un hold no invalida nada: lo acota el TTL.
- **Una entrada por cursor y límite** ([ADR-0014](0014-paginacion-por-cursor-y-consulta-de-evento.md)). Para invalidarlas, la clave lleva un **número de versión** que se incrementa: es una sola operación, y las entradas anteriores vencen solas.
- **Redis caído:** se responde desde PostgreSQL, con un tiempo de espera corto hacia Redis para no volver lenta la consulta.
- **Falla la invalidación:** la operación es exitosa y el error se registra. No se crea un proceso de reparación: el error se corrige solo al vencer el TTL, mientras que un pago perdido no.

`GET /eventos/{id}` no usa cache por ahora: es una consulta por clave primaria.

## Alternativas consideradas

- **Sin cache:** cada consulta cuenta boletos en PostgreSQL. Es lo más simple y habría que medirlo, pero el requisito de latencia bajo carga se vuelve difícil de garantizar.
- **Cache en memoria de la aplicación (por ejemplo, Caffeine):** con **una sola instancia** bastaría, sin red ni cuota de Redis. Se eligió Redis por dos razones: una instancia más no compartiría el cache, y el objetivo del proyecto es demostrar Redis como dependencia real, con sus modos de fallo (caída, lentitud, invalidación fallida).
- **TTL largo (minutos):** menos consultas, pero un dato mucho más atrasado a cambio de muy poco.
- **Actualizar el cache al reservar (write-through):** exige mantener coherentes dos copias en cada reserva y abre carreras entre escrituras. La invalidación es más simple.
- **Invalidar borrando cada clave:** con paginación hay muchas claves y hay que localizarlas. El número de versión lo resuelve con una operación.

## Consecuencias

- Se gana: `GET /eventos` aguanta la carga sin que la base lo note.
- Costo: el conteo puede ir atrasado hasta 30 segundos. Por eso `boletosDisponibles` es informativo, y una reserva puede fallar con `409` aunque el listado mostrara boletos.
- Costo: una dependencia más, con su camino de fallo que hay que probar (Redis caído, invalidación fallida).
- Todo error de desincronización queda acotado por el TTL.
- Se revisaría si la medición mostrara que el cache no ayuda.
