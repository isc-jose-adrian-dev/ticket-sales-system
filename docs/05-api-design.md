# Diseño de la API - Sistema de Reservas y Venta de Boletos

*Fecha: 2026-12-12 · Estado: en diseño*

Este documento define el **contrato** de la API antes de implementarla (design-first). Parte de la tabla de endpoints del [diseño del sistema](03-system-design.md#4-interfaz-de-la-api), la detalla y cierra sus preguntas abiertas. Los requisitos están en la [especificación](01-spec.md) y el modelo de datos en el [diseño de base de datos](04-database-design.md).

Proceso seguido:

1. Recursos
2. Operaciones
3. Contratos
4. Errores
5. Convenciones transversales
6. Seguridad en el contrato
7. Contrato ejecutable (OpenAPI) y prueba en papel

## 1. Recursos

**Criterio.** Un recurso se expone si el cliente tiene algo que hacer con él (operaciones propias) o algo que leer por separado. Todo lo expuesto se vuelve contrato: agregar un recurso después es barato, retirarlo rompe a los clientes.

| Concepto | ¿Se expone? | Razón |
| --- | --- | --- |
| Evento | Sí | El organizador lo crea y cualquier visitante lo consulta |
| Reserva | Sí | El comprador la crea y consulta su estado y el resultado del pago |
| Boleto | No | No hay butacas ni operaciones a nivel boleto; el comprador pide y ve una **cantidad**, no boletos concretos |
| Mensaje outbox | No | Detalle interno de la entrega de mensajes |
| Pago | Sí, como **sub-recurso singleton** de la reserva | Ver abajo |

### El pago es un singleton de la reserva

- Una reserva tiene como máximo **un** pago: la clave de idempotencia se genera una sola vez y un rechazo del proveedor es un estado final (el comprador no reintenta). Por eso la URI es `/reservas/{id}/pago`, en singular. Un `/pagos` en plural sugeriría varios pagos por reserva, y el modelo no lo permite.
- El pago no tiene tabla propia y su resultado ya es visible en el estado de la reserva (`pagada`, `rechazada`, `requiere_reembolso`), lo que cubre RF-10. No se agrega un `GET .../pago` hasta que un cliente lo necesite.
- Los "3 intentos" del diseño son reintentos técnicos del consumidor ante fallos temporales; el comprador no participa.

### Solicitar el pago dos veces (cierra el riesgo #2 del diseño)

Si `POST /reservas/{id}/pago` se recibe cuando la reserva **ya está en `en_pago`**, responde `202 Accepted` con el mismo `Location`, sin crear ni cambiar nada. La operación es idempotente.

**Razonamiento.** El cliente no puede saber si su primera petición llegó (una conexión cortada, un doble clic). Con una respuesta idempotente el reintento siempre es seguro y no exige lógica especial. Un `409` obligaría al cliente a interpretar como "todo va bien" lo que parece un error.

**Frontera.** Si la reserva está `pagada`, `rechazada`, `expirada` o `requiere_reembolso`, la solicitud ya no tiene sentido y responde `409`.

## 2. Operaciones

**Criterio.** Para cada operación: ¿es segura (no modifica nada)?, ¿es idempotente (repetirla da el mismo resultado)? y, sobre todo, **¿qué pasa si el cliente la repite sin saber si la primera llegó?** En producción las conexiones se cortan; el cliente reintenta a ciegas.

| Operación | Método y URI | Segura | Idempotente | Éxito |
| --- | --- | --- | --- | --- |
| Crear evento | `POST /eventos` | No | No | `201` |
| Consultar eventos | `GET /eventos` | Sí | Sí | `200` |
| Reservar | `POST /reservas` | No | Sí, por clave natural | `201` la primera vez, `200` en un reintento, con `Location` |
| Consultar reserva | `GET /reservas/{id}` | Sí | Sí | `200` |
| Solicitar pago | `POST /reservas/{id}/pago` | No | Sí, si ya está en `en_pago` | `202` con `Location` hacia la reserva |

Las URIs usan sustantivos en plural y en español, como en el resto del proyecto; la acción la expresa el método HTTP.

### Reintento de `POST /reservas`

**Problema.** El servidor crea la reserva, pero la respuesta `201` se pierde. El cliente reintenta, el índice único parcial ([ADR-0002](adr/0002-indice-unico-parcial-reserva-en-curso.md)) lo rechaza con `409` y el comprador se queda con una reserva cuyo id nunca recibió.

**Decisión.** La pareja (comprador, evento) funciona como **clave natural de idempotencia**. Si el comprador ya tiene una reserva en curso para ese evento:

- **Misma cantidad:** es un reintento. Responde `200` con la reserva existente, el mismo cuerpo y el mismo `Location` que la primera vez. Se usa `200` y no `201` porque no se creó nada nuevo; el cliente debe tratar ambos como éxito.
- **Distinta cantidad:** la intención cambió, ya no es un reintento. Responde `409` e incluye el id de la reserva existente. Devolver la existente haría creer al cliente que su nueva petición se cumplió.

**Alternativa descartada.** Un header `Idempotency-Key` enviado por el cliente es la solución estándar y más exacta, pero exige guardar claves, definir su vigencia y manejar su concurrencia. Aquí la clave natural ya existe en el modelo y cubre el caso, con menos piezas.

**Costo.** No distingue un reintento de una segunda petición deliberada con la misma cantidad, pero ambos producen el mismo efecto: el comprador ya tiene esa reserva.

### Reintento de `POST /eventos`

No hay una clave natural (dos eventos pueden compartir nombre y fecha), así que un reintento **crea un segundo evento, con otro id**. Se acepta: es una operación del organizador, poco frecuente y de bajo impacto, y el límite de 1,000 boletos acota el daño. El cuerpo de la respuesta incluye el id, de modo que el organizador puede notar el duplicado, que también aparece en `GET /eventos`.

### `Location` de `POST /eventos`

**Problema.** Las respuestas `201` apuntan con `Location` al recurso creado, pero no existe `GET /eventos/{id}`.

**Decisión.** `POST /eventos` **no devuelve `Location`**: responde `201` con el evento creado en el cuerpo, id incluido. No se agrega `GET /eventos/{id}`, porque el organizador no tiene nada que leer por separado y todo lo que se expone se vuelve contrato (criterio del paso 1).

**Se revisaría si** apareciera un cliente que necesitara consultar un evento individual.

## Decisiones pendientes

- Ninguna por ahora.
