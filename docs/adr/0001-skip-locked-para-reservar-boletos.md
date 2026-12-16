# ADR-0001: Reservar boletos con `SELECT ... FOR UPDATE SKIP LOCKED` en PostgreSQL

- **Estado:** Aceptada
- **Fecha:** 2026-12-09

## Contexto

Dos compradores pueden pedir a la vez el último boleto. Si el código lee cuántos quedan y después los aparta, ambos ven que alcanza y se produce una sobreventa (*check-then-act*). La aplicación puede tener más de una instancia y los boletos de un evento son intercambiables (admisión general).

## Decisión

El control se hace en la base de datos. Dentro de una transacción se seleccionan los boletos libres con `FOR UPDATE SKIP LOCKED`; si no se obtiene la cantidad pedida, se deshace todo y se responde `409`.

## Alternativas consideradas

- **Solo una transacción:** con `READ COMMITTED` dos transacciones pueden leer los mismos boletos libres.
- **Procedimiento almacenado:** cambia dónde vive el código, no la concurrencia.
- **`synchronized` en la aplicación:** solo protege una instancia; con `@Transactional` en el mismo método el candado se libera antes del commit.
- **Bloqueo optimista:** con mucha competencia genera muchos fallos y reintentos.
- **`FOR UPDATE` sin `SKIP LOCKED`:** forma colas de espera por boletos que son intercambiables.

## Consecuencias

- Se gana: 0 sobreventas, funcionamiento con varias instancias y poca espera.
- Costo: una petición puede recibir `409` porque otra tenía boletos bloqueados y después los soltó; un reintento la resuelve.
- Se revisaría si el comprador eligiera butacas concretas.
- La prueba de concurrencia debe usar compradores distintos (ver ADR-0002).
