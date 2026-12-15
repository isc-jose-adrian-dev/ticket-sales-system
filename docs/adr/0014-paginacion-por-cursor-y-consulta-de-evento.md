# ADR-0014: Paginar el listado de eventos por cursor y consultar un evento por id

- **Estado:** Aceptada
- **Fecha:** 2026-12-14

## Contexto

`GET /eventos` es público y no hay un tope de cuántos eventos se pueden crear: un organizador puede crear muchos, y otra cuenta puede crear más. Una respuesta sin límite es un riesgo para la memoria de Render y para el tamaño de lo que se guarda en Redis.

El listado solo muestra eventos con `fecha` posterior a ahora, así que **el conjunto cambia con el paso del tiempo**: cada evento sale cuando llega su hora.

Además, la reserva guarda solo `eventoId`. Con un listado paginado no se puede buscar un evento por id, y el comprador que consulta su reserva necesita saber de qué evento es.

## Decisión

**Paginación por cursor.** `GET /eventos` se ordena por `fecha` ascendente, con `id` como desempate (un UUID versión 7 es ordenable por tiempo).

- Parámetros: `limite` (de 1 a 50, 20 por defecto, configurables) y `despues` (cursor opaco).
- Respuesta: `{ "datos": [...], "siguiente": "<cursor>" }`, con `siguiente: null` en la última página.
- El cursor es el `(fecha, id)` del último evento visto, codificado en Base64 y **opaco** para el cliente. Uno alterado responde `400`, y un `limite` fuera de rango también: no se ajusta en silencio.
- Se piden `limite + 1` filas para saber si hay otra página.
- Índice `evento (fecha, id)`.

**`GET /eventos/{id}`.** Público, con el mismo contrato que un elemento del listado. Devuelve el evento **aunque ya haya pasado**, y `404` (`evento_no_encontrado`) si no existe. `POST /eventos` apunta a él con `Location`.

### Historia de la decisión

Primero se descartó `GET /eventos/{id}`: el organizador no tenía nada que leer por separado, y se dejó escrito que se revisaría si apareciera un cliente que necesitara consultar un evento individual. Ese cliente apareció al decidir la paginación. La decisión se revisó porque su supuesto dejó de ser cierto.

## Alternativas consideradas

- **Paginación por desplazamiento (`pagina` y `tamano`):** es más simple, da el total y permite saltar de página. Con un conjunto que cambia mientras el cliente navega, mueve las posiciones y produce duplicados u omisiones.
- **No paginar:** la respuesta crece sin tope.
- **Copiar el nombre del evento en la reserva:** evita el endpoint, pero ata el contrato de la reserva a la forma del evento y obliga a un `JOIN` en cada consulta.
- **Aceptar el costo y recorrer páginas para encontrar un evento:** con un cursor ni siquiera hay un atajo.

## Consecuencias

- Se gana: un listado estable aunque el conjunto cambie, y un tamaño de respuesta acotado.
- Costo: no se puede saltar a una página concreta ni se conoce el total; hay que escribir la consulta, un cursor opaco con su validación y el índice.
- Con cache ([ADR-0011](0011-cache-de-disponibilidad-la-base-decide.md)), hay una entrada por cursor y límite.
- Un endpoint más, público y con el mismo límite de peticiones por IP.
- Se revisaría si hubiera una interfaz que necesitara ir a una página concreta.
