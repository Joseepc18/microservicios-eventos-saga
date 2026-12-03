# Evidencia P04 · Reenvío del mismo `eventId` sin duplicar el efecto

- **Script:** [`scripts/p04-duplicado-event-id.sh`](../../../scripts/p04-duplicado-event-id.sh)
- **Salida completa:** [salida.txt](salida.txt)
- **Logs correlacionados:** [logs-saga.txt](logs-saga.txt)
- **Ejecución:** `2026-12-03 23:49:56 UTC` sobre el entorno limpio de Docker Compose (`10` contenedores saludables).

## Resultado esperado

1. Se completa un pedido normal (`POST /api/pedidos`, 2 unidades a `10.00` = `20.00` / `2000` centavos, `mp-demo-1`) hasta `CONFIRMADO`, descontando `2` unidades de stock y `2000` centavos de saldo una única vez.
2. Se toman los sobres originales publicados en el outbox y se republica cada uno en `saga.exchange` con exactamente el **mismo `eventId`** hacia los tres consumidores:
   - `inventario.comando.reservar` → `servicio-productos`
   - `inventario.evento.reservado` → `servicio-pedidos`
   - `pago.comando.procesar` → `servicio-pagos`
3. Cada servicio detecta el `eventId` ya registrado en su tabla `mensaje_procesado`, confirma el mensaje (`ACK`) sin enviarlo a `.retry` ni a `.dlq`, y no duplica descuentos de stock ni saldo, reservas, cobros, transiciones ni nuevas filas de `outbox`.

## Resultado obtenido

- **Pedido inicial de referencia:**
  - `POST /api/pedidos` respondió `202` (`0,085 s`) con `pedidoId=3` y `correlationId=f10d5732-d211-4401-b623-d87fe9096896`, convergiendo a `CONFIRMADO`.
  - Tras el flujo inicial: stock del producto `8` pasó de `100000` a `99998`, y saldo de `mp-demo-1` pasó de `4996000` a `4994000` centavos.
- **Reenvío con el mismo `eventId` (todos `HTTP 200 {"routed":true}`):**
  - `inventario.comando.reservar` (`eventId=699f57ba-677b-48e4-861e-aea6b35c6fcf`).
  - `inventario.evento.reservado` (`eventId=1cf94696-7ff0-4b4e-b9e0-701618ce28ac`).
  - `pago.comando.procesar` (`eventId=eb5eedc5-8558-41b9-b42b-13f25155a152`).
- **Ausencia de efectos duplicados:**
  - Las 9 colas de RabbitMQ quedaron en `0` mensajes (sin acumular en `.retry` ni en ninguna `.dlq`).
  - `productos_db`: stock intacto en `99998`, `1` reserva (`RESERVADA`, `cantidad=2`), `1` fila en `outbox` y `1` fila en `mensaje_procesado`.
  - `pedidos_db`: estado `CONFIRMADO`, `3` transiciones exactas (`NULL -> PENDIENTE -> INVENTARIO_RESERVADO -> CONFIRMADO`), `2` filas en `outbox` y `2` en `mensaje_procesado`.
  - `pagos_db`: saldo intacto en `4994000` centavos, `1` cobro (`APROBADO`, `monto_centavos=2000`), `1` fila en `outbox` y `1` fila en `mensaje_procesado`.
- **Confirmación explícita en logs (`logs-saga.txt`):**
  - `servicio-productos-2` (instancia distinta a `servicio-productos-1`, que procesó el mensaje original) registró: `Mensaje duplicado tipo=inventario.comando.reservar: se confirma sin repetir el efecto`.
  - `servicio-pedidos` registró: `Mensaje duplicado tipo=inventario.evento.reservado: se confirma sin repetir el efecto`.
  - `servicio-pagos` registró la segunda confirmación idempotente (`"msg":"Comando de cobro confirmado"`) para el mismo `eventId=eb5eedc5-8558-41b9-b42b-13f25155a152` sin modificar el cobro ni el saldo.
- **Verificación automática del script:** `fallos=0` (`P04 OK`).

## Conclusión

**P04 aprobada.** La deduplicación transaccional por `eventId` en `mensaje_procesado` garantiza consumo idempotente en los tres servicios (incluso entre distintas instancias de `servicio-productos`): los duplicados reciben `ACK` y se descartan sin repetir descuentos de inventario, cobros ni transiciones de la Saga.
