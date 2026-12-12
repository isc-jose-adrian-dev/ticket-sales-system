# ADR-0009: Identificar al comprador por el identificador del token, sin tabla propia

- **Estado:** Aceptada
- **Fecha:** 2026-12-11

## Contexto

La autenticación y los roles los resuelve Keycloak, y el sistema no tiene gestión de usuarios ni perfiles. La reserva necesita saber quién la hizo para aplicar la regla de una reserva en curso por comprador y evento, y para responder `404` ante una reserva ajena ([ADR-0005](0005-404-en-recursos-ajenos.md)).

El token ya trae el identificador del usuario (`sub`). La pregunta era si el sistema debe además guardar una entidad `comprador`.

## Decisión

No hay tabla `comprador`. La reserva guarda `comprador_id`, el `sub` del token, como `UUID` sin clave foránea. La identidad sale siempre del token, nunca del cuerpo de la petición.

Las restricciones que usan al comprador (el índice único parcial del [ADR-0002](0002-indice-unico-parcial-reserva-en-curso.md)) trabajan directamente sobre esa columna.

## Alternativas consideradas

- **Tabla `comprador` como perfil local** (id, nombre, correo), creada la primera vez que el usuario hace una petición: sería una copia que sincronizar con Keycloak, sin ningún dato propio del sistema que la justifique.
- **Tabla con credenciales propias:** duplicaría la responsabilidad de Keycloak y abriría otra superficie de seguridad. La autenticación sigue en Keycloak.
- **Copiar nombre o correo en cada reserva:** no hay ningún requisito que los use; la notificación es un log.

## Consecuencias

- Se gana: una tabla menos y nada que sincronizar con Keycloak.
- Costo: se pierde la clave foránea. La base no puede detectar un id inventado por un script o un error de código; la garantía está en la firma del token que valida la API.
- Costo: si se recreara el realm, los usuarios nuevos tendrían otros `sub` y las reservas anteriores quedarían huérfanas. Es un riesgo aceptado para la demo, porque Cloud-IAM no ofrece respaldos del realm.
- Se revisaría si hiciera falta correo o perfil (notificaciones reales, reportes por comprador): la tabla se agregaría con una migración.
