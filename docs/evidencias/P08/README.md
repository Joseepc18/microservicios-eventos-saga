# Evidencia P08 · Caída del broker y recuperación con Transactional Outbox

- **Script:** [`scripts/p08-broker-caido.sh`](../../../scripts/p08-broker-caido.sh)
- **Salida completa:** [salida.txt](salida.txt)
- **Logs correlacionados:** [logs-saga.txt](logs-saga.txt)
- **Ejecución:** `2026-12-03 22:10:44 UTC` sobre el entorno limpio de Docker Compose (`impl-issue-8`), deteniendo únicamente `rabbitmq`.

## Resultado esperado

1. Al detener solo `rabbitmq`, el Gateway y los servicios Java siguen respondiendo (`/actuator/health` en `200`) y `servicio-pagos` mantiene su validación gRPC saludable (`SERVING`).
2. `POST /api/pedidos` con `mp-demo-1` (2 unidades a `10.00` = `20.00` / `2000` centavos) responde `202` (`PENDIENTE`) y deja exactamente `1` fila pendiente en `pedidos_db.outbox` (`inventario.comando.reservar`, `enviado_en IS NULL`), sin reserva en `productos_db` ni cobro en `pagos_db`.
3. Al iniciar nuevamente `rabbitmq` sin reiniciar ningún microservicio, el despachador del outbox reconecta y publica el comando pendiente, el pedido llega a `CONFIRMADO` y no se producen efectos duplicados (una sola reserva, un solo cobro, stock y saldo descontados una sola vez).

## Resultado obtenido

- **Con `rabbitmq` detenido (`Exited`):**
  - `GET /actuator/health` en el Gateway respondió `200` y `servicio-pagos` respondió `SERVING` en su healthcheck gRPC.
  - `POST /api/pedidos` respondió `202` (`0,064 s`) con `pedidoId=2`, `estado=PENDIENTE` y `correlationId=664fc9da-df21-406d-816c-159898e40019`.
  - Tras esperar 3 s, `pedidos_db.outbox` tenía `1` fila pendiente (`id=3`, `tipo=inventario.comando.reservar`, `enviado_en` nulo), `0` reservas en `productos_db` y `0` cobros en `pagos_db`.
  - En `logs-saga.txt`, `DespachadorOutbox` registró cada intento fallido manteniendo el mensaje pendiente mientras el broker no respondía.
- **Tras `docker compose start rabbitmq` (sin reiniciar servicios):**
  - El pedido `2` alcanzó `CONFIRMADO` **15 s** después de iniciar `rabbitmq`.
  - Los 5 servicios (`api-gateway`, `servicio-productos-1`, `servicio-productos-2`, `servicio-pedidos` y `servicio-pagos`) mantuvieron exactamente el mismo `StartedAt` inicial (cero reinicios).
  - `pedidos_db.outbox` quedó con `0` pendientes y los 2 comandos marcados con `enviado_en` (`inventario.comando.reservar` a las `22:11:38.99Z` y `pago.comando.procesar` a las `22:11:42.01Z`).
  - Transiciones exactas sin duplicados: `NULL -> PENDIENTE`, `PENDIENTE -> INVENTARIO_RESERVADO`, `INVENTARIO_RESERVADO -> CONFIRMADO` (3 filas).
  - Sin efectos duplicados: `1` fila en `productos_db.reserva_inventario` (`RESERVADA`, stock `100000 -> 99998`), `1` fila en `pagos_db.cobro` (`APROBADO`, saldo de `mp-demo-1` `4998000 -> 4996000` centavos) y conteos exactos en `mensaje_procesado` (`pedidos_db=2`, `productos_db=1`, `pagos_db=1`).
- **Verificación automática del script:** `fallos=0` (`P08 OK`).

## Conclusión

**P08 aprobada.** La caída de RabbitMQ no interrumpe la creación de pedidos ni la salud HTTP/gRPC; Transactional Outbox retiene el comando hasta que el broker vuelve y la Saga se completa automáticamente sin reiniciar servicios y sin duplicar reservas ni cobros.
