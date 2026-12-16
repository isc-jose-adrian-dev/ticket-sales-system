# ADR-0015: Errores con Problem Details y un `codigo` estable

- **Estado:** Aceptada
- **Fecha:** 2026-12-14

## Contexto

Un cliente que recibe un error debe poder corregir su petición **sin leer el código del servidor**. Además, una vez que existen clientes, cambiar la forma de los errores los rompe, así que es una decisión difícil de revertir.

La API tiene errores de naturaleza distinta que un mismo `409` o `400` no distinguiría: no alcanzan los boletos (y cuántos quedan), ya existe una reserva en curso (y cuál), el evento no existe o ya pasó.

## Decisión

Todos los errores usan el formato **Problem Details** ([RFC 9457](https://www.rfc-editor.org/rfc/rfc9457), `application/problem+json`), que Spring Boot soporta de forma nativa.

- **`codigo`:** identificador estable. **El cliente decide con él, nunca con `detail`**, que es una frase para una persona y puede mejorarse sin avisar.
- **`errores`:** en una validación (`400`), la lista de `{ campo, mensaje }` con **todos** los errores encontrados, no solo el primero.
- **Campos extra** cuando el cliente los necesita para actuar: `disponibles`, `reservaId`.
- **`type` queda en `about:blank`**: la identificación la lleva `codigo`.
- **Sin detalles internos:** nunca trazas, nombres de restricciones ni consultas.

El código HTTP responde a "¿qué debe hacer el cliente?":

| Código | Cuándo |
| --- | --- |
| `400` | La petición está mal construida: corregirla y reenviarla |
| `404` | El recurso de la URL no existe (o la reserva es ajena, [ADR-0005](0005-404-en-recursos-ajenos.md)) |
| `409` | La petición es válida pero el **estado** actual lo impide, y podría cambiar |
| `422` | Está bien formada, pero apunta a algo que **no existe**: el `eventoId` del cuerpo |

El mismo `codigo` `evento_no_encontrado` se usa con `404` si el evento está en la URL y con `422` si está en el cuerpo: el código HTTP dice dónde estaba la referencia y el `codigo` dice qué falta.

## Alternativas consideradas

- **Un formato propio:** cada API inventa uno, y ni los clientes ni las herramientas lo reconocen.
- **Solo el código HTTP, sin cuerpo:** el cliente no sabe qué corregir.
- **Devolver solo el primer error:** el cliente reenvía una vez por cada error.
- **`type` con una URL de documentación por error:** obliga a mantener páginas por cada tipo. Se revisaría si hubiera documentación pública por tipo de error.
- **`400` para todo, incluido el evento inexistente:** no distingue "corrige la forma" de "esa referencia no existe". **`404` para el evento del cuerpo:** el cliente pensaría que el endpoint `/reservas` no existe.

## Consecuencias

- Se gana: una sola forma de leer cualquier error, y mensajes que permiten corregir sin leer el servidor.
- Costo: Spring no hace esto por defecto. Hay que configurar el rechazo de campos desconocidos, recolectar todos los errores de validación y personalizar los `401` y `403`, que Spring Security devuelve vacíos.
- Agregar un `codigo` es compatible; cambiar o quitar uno rompe a los clientes.
- El catálogo completo está en el [diseño de la API](../05-api-design.md#4-errores).
