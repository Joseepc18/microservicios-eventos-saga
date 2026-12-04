# Evidencia P02 · Consumidor apagado y mensajes pendientes en la cola

- **Script:** [`scripts/p02-consumidor-apagado.sh`](../../../scripts/p02-consumidor-apagado.sh)
- **Salida completa:** [salida.txt](salida.txt)
- **Logs correlacionados:** [logs-saga.txt](logs-saga.txt)
- **Ejecución:** `2026-12-03 23:46:09 UTC` desde un entorno limpio con Docker Compose (`10` contenedores saludables, volúmenes nuevos).

## Resultado esperado

Al recrear las dos instancias de `servicio-productos` (`servicio-productos-1` y `servicio-productos-2`) con `SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=false`:

1. La cola `inventario.comandos` queda con `0` consumidores activos, mientras la API REST de `servicio-productos` (`GET /api/productos/{id}`) sigue respondiendo `200`.
2. `POST /api/pedidos` con un producto válido y `mp-demo-1` (`2` unidades a `10.00` = `20.00` / `2000` centavos) valida el medio de pago por gRPC, responde `202` en estado `PENDIENTE` y publica `inventario.comando.reservar` desde `pedidos_db.outbox`.
3. El comando queda retenido en `inventario.comandos` (`messages_ready=+1`, `consumers=0`), el pedido permanece en `PENDIENTE` y no se produce ningún efecto prematuro en `productos_db` (cero reservas, stock sin descontar) ni en `pagos_db` (cero cobros, saldo sin descontar).

## Resultado obtenido

- **Consumidor apagado y REST operativo:**
  - Tras recrear `servicio-productos-1` y `servicio-productos-2` con `auto-startup=false`, `rabbitmqctl list_queues` mostró `inventario.comandos` con `consumers=0` y `messages_ready=0`.
  - `GET /api/productos/6` respondió `200` (`0,118 s`), confirmando que el servicio REST sigue disponible aunque el consumidor AMQP esté apagado.
- **Pedido creado y mensaje pendiente en cola:**
  - `POST /api/pedidos` respondió `202` (`1,410 s`) con `pedidoId=1`, `estado=PENDIENTE`, `total=20.00` y `correlationId=05898eb2-af6f-4d90-9eef-eb77a8fe2cd4`.
  - `pedidos_db.outbox` marcó `inventario.comando.reservar` (`event_id=f33912b1-0689-4467-ae9c-15993d956af6`) como enviado (`enviado=t`).
  - `rabbitmqctl list_queues` mostró `inventario.comandos` con `messages_ready=1`, `messages_unacknowledged=0`, `messages=1` y `consumers=0`.
- **Sin efectos prematuros:**
  - `GET /api/pedidos/1?consistencia=fuerte` devolvió `estado=PENDIENTE` con una sola transición (`NULL -> PENDIENTE`).
  - `productos_db`: `0` filas en `reserva_inventario`, `0` en `mensaje_procesado` y stock sin cambios (`100000`).
  - `pagos_db`: `0` filas en `cobro` y saldo de `mp-demo-1` sin cambios (`5000000` centavos).
  - En `logs-saga.txt` aparece la validación gRPC (`servicio-pedidos` y `servicio-pagos`) y la publicación del outbox, sin ninguna línea de procesamiento en `servicio-productos-1` ni `servicio-productos-2`.
- **Limpieza posterior:** Al finalizar las comprobaciones, el script volvió a encender los consumidores (`auto-startup=true`, `consumers=2`) y dejó el entorno limpio y repetible.
- **Verificación automática del script:** `fallos=0` (`P02 OK`).

## Conclusión

**P02 aprobada.** Apagar los consumidores de `servicio-productos` con `SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=false` desacopla el procesamiento asíncrono sin interrumpir la creación de pedidos ni las consultas REST; RabbitMQ retiene el comando en `inventario.comandos` sin pérdida y sin producir reservas ni cobros prematuros.
