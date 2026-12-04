# Evidencia P03 · Consumidor encendido y convergencia al estado esperado

- **Script:** [`scripts/p03-recuperacion-consumidor.sh`](../../../scripts/p03-recuperacion-consumidor.sh)
- **Salida completa:** [salida.txt](salida.txt)
- **Logs correlacionados:** [logs-saga.txt](logs-saga.txt)
- **Ejecución:** `2026-12-03 23:48:07 UTC` sobre el entorno limpio de Docker Compose (`10` contenedores saludables).

## Resultado esperado

1. Con el consumidor AMQP de `servicio-productos` apagado (`auto-startup=false`), un pedido nuevo (`POST /api/pedidos`, 2 unidades a `10.00` = `20.00` / `2000` centavos, `mp-demo-1`) responde `202` (`PENDIENTE`) y deja su comando `inventario.comando.reservar` acumulado en `inventario.comandos` (`messages_ready=1`, `consumers=0`).
2. Al volver a encender el consumidor en las dos instancias (`SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=true`), `inventario.comandos` vuelve a tener `2` consumidores activos, drena el mensaje pendiente (`messages_ready=0`) y la Saga converge automáticamente hasta `CONFIRMADO`.
3. Todas las transiciones (`NULL -> PENDIENTE -> INVENTARIO_RESERVADO -> CONFIRMADO`), el descuento único de stock (`2` unidades), la reserva (`RESERVADA`), el cobro único (`APROBADO`, `2000` centavos) y los registros de `outbox` y `mensaje_procesado` quedan consistentes en las tres bases.

## Resultado obtenido

- **Mensaje pendiente previo a la recuperación:**
  - `POST /api/pedidos` respondió `202` (`0,080 s`) con `pedidoId=2`, `estado=PENDIENTE` y `correlationId=ce392535-ec8f-43ea-b9ac-534a370e43ea`.
  - Con `auto-startup=false`, `inventario.comandos` registró `messages_ready=1`, `messages=1` y `consumers=0`.
- **Encendido del consumidor y convergencia:**
  - Al recrear `servicio-productos-1` y `servicio-productos-2` con `auto-startup=true`, `inventario.comandos` recuperó `2` consumidores activos y quedó drenada (`messages_ready=0`).
  - El pedido `2` alcanzó `CONFIRMADO` (`motivo=null`) **39 s** después de iniciar la recreación de las instancias (el consumo y cierre de la Saga ocurrió en menos de 2 s desde que levantó el consumidor: reserva a las `23:49:30.320Z` y `CONFIRMADO` a las `23:49:32.130Z`).
- **Consistencia en las tres bases de datos:**
  - `pedidos_db.pedido_transicion`: 3 filas exactas (`NULL -> PENDIENTE`, `PENDIENTE -> INVENTARIO_RESERVADO`, `INVENTARIO_RESERVADO -> CONFIRMADO`).
  - `pedidos_db.outbox`: `inventario.comando.reservar` y `pago.comando.procesar` marcados como enviados (`enviado=t`).
  - `productos_db`: stock del producto `7` pasó de `100000` a `99998`; `1` fila en `reserva_inventario` (`RESERVADA`, `cantidad=2`); `1` mensaje en `mensaje_procesado`.
  - `pagos_db`: saldo de `mp-demo-1` pasó de `4998000` a `4996000` centavos; `1` fila en `cobro` (`APROBADO`, `monto_centavos=2000`); `1` mensaje en `mensaje_procesado`.
- **Trazabilidad:** En `logs-saga.txt`, el mismo `correlationId` aparece en `servicio-pedidos`, `servicio-productos-1` (consumo y reserva), `servicio-productos-2` (despacho del outbox con `FOR UPDATE SKIP LOCKED`) y `servicio-pagos` (validación gRPC y cobro confirmado).
- **Verificación automática del script:** `fallos=0` (`P03 OK`).

## Conclusión

**P03 aprobada.** Al reactivar el consumidor de `servicio-productos`, RabbitMQ entrega el comando retenido sin pérdida, la cola se drena por completo y la Saga converge de manera automática y consistente a `CONFIRMADO` sin duplicar reservas ni cobros.
