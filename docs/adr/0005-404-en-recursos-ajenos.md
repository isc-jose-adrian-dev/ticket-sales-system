# ADR-0005: Responder `404` ante una reserva ajena

- **Estado:** Aceptada
- **Fecha:** 2026-12-09

## Contexto

Con un token válido y el rol `buyer`, un comprador puede pedir `GET /reservas/{id}` o `POST /reservas/{id}/pago` sobre una reserva de otra persona. Validar solo el rol no basta: hay que comprobar que la reserva sea suya (BOLA / IDOR). Falta decidir qué responder.

## Decisión

- **Sin token válido:** `401`.
- **Token válido, sin el rol requerido:** `403`.
- **Rol correcto, reserva ajena:** `404`, y se registra el intento en los logs.

## Alternativas consideradas

- **`403` sobre una reserva ajena:** es correcto en semántica, pero confirma que el recurso existe. Probando ids, alguien podría deducir qué reservas hay y cuántas.

## Consecuencias

- Se gana: no se revela qué existe.
- Costo: depurar cuesta más; se compensa con el registro en logs.
- Usar ids difíciles de adivinar (UUID) ayuda, pero no sustituye la comprobación de dueño.
- Se revisaría si la existencia del recurso no fuera sensible.
