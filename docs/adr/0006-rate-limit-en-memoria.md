# ADR-0006: Limitar las peticiones con un contador en memoria

- **Estado:** Aceptada
- **Fecha:** 2026-12-09

## Contexto

La consulta de eventos es pública y los servicios gratuitos tienen cuotas limitadas. Hace falta limitar las peticiones por IP (consulta pública) y por usuario (endpoints autenticados): 60 y 30 por minuto, valores iniciales configurables. El contador debe vivir en algún sitio.

## Decisión

El contador vive en la memoria de la aplicación, porque la demo corre en una sola instancia. Al superar el límite se responde `429` con `Retry-After`.

## Alternativas consideradas

- **Redis:** el contador sería compartido entre instancias, pero añade una llamada de red a cada petición y consume cuota del plan gratuito. Si Redis cayera habría que decidir entre dejar pasar (*fail-open*) o rechazar todo; se dejaría pasar y se registraría la falla.

## Consecuencias

- Se gana: simplicidad y ninguna cuota extra.
- Costo: el contador se pierde al reiniciar o suspenderse la aplicación, y con varias instancias cada una contaría por separado. Habría que moverlo a Redis.
- Frena abusos sencillos; no protege de un ataque distribuido (DDoS).
- A resolver al implementar: obtener la IP real detrás del proxy de Render, evitar que los contadores crezcan sin límite y elevar el límite durante la prueba de carga.
