# Evidencia P06 · Mensaje no procesable en la DLQ sin bloquear el resto

- **Script:** [`scripts/p06-mensaje-dlq.sh`](../../../scripts/p06-mensaje-dlq.sh)
- **Salida completa:** [salida.txt](salida.txt)
- **Logs correlacionados:** [logs-saga.txt](logs-saga.txt)
- **Ejecución:** `2026-12-03 23:50:34 UTC` sobre el entorno limpio de Docker Compose (`10` contenedores saludables).

## Resultado esperado

1. Al publicar un mensaje con cuerpo mal formado (JSON inválido) en `saga.exchange` con routing key `inventario.comando.reservar`, `servicio-productos` detecta un fallo permanente de decodificación y hace `basicNack(requeue=false)` de inmediato, sin pasar por `inventario.comandos.retry`.
2. RabbitMQ enruta el mensaje a través de `saga.dlx` hacia `inventario.comandos.dlq` con la cabecera `x-death` (`reason=rejected`, `queue=inventario.comandos`), dejando `inventario.comandos` e `inventario.comandos.retry` en `0`.
3. Con el mensaje descartado aún en la DLQ, un pedido válido posterior (`POST /api/pedidos`, 2 unidades a `10.00` = `20.00` / `2000` centavos, `mp-demo-1`) recorre toda la Saga hasta `CONFIRMADO` sin quedar bloqueado.

## Resultado obtenido

- **Publicación y descarte inmediato a la DLQ:**
  - Se publicó el cuerpo mal formado `{json-mal-formado-p06-20261203235041` en `saga.exchange` (`HTTP 200 {"routed":true}`).
  - En `2 s` (sin espera de TTL de `5 s` en `.retry`), `inventario.comandos.dlq` pasó de `0` a `1`, mientras `inventario.comandos` e `inventario.comandos.retry` quedaron en `0`.
  - La inspección de `inventario.comandos.dlq` (`ack_requeue_true`) confirmó el payload exacto `{json-mal-formado-p06-20261203235041`, `exchange="saga.dlx"`, `routing_key="inventario.comandos"` y `x-death` con `"reason":"rejected"`, `"exchange":"saga.exchange"` y `"queue":"inventario.comandos"`.
  - En `logs-saga.txt`, `servicio-productos-1` registró: `ERROR ... AtencionEntregas : Mensaje mal formado en inventario.comandos, va a la DLQ: El cuerpo no es un JSON válido`.
- **Pedido válido posterior sin bloqueo:**
  - Con el mensaje inválido conservado en `inventario.comandos.dlq` (`1` mensaje), `POST /api/pedidos` respondió `202` (`0,047 s`) con `pedidoId=4` y `correlationId=793ca0ae-f780-4958-92b4-0f526a388f5d`.
  - El pedido `4` alcanzó `CONFIRMADO` en ~3 s con las `3` transiciones exactas (`NULL -> PENDIENTE -> INVENTARIO_RESERVADO -> CONFIRMADO`).
  - `productos_db`: stock del producto `9` pasó de `100000` a `99998`; `1` fila en `reserva_inventario` (`RESERVADA`, `cantidad=2`).
  - `pagos_db`: saldo de `mp-demo-1` pasó de `4994000` a `4992000` centavos; `1` fila en `cobro` (`APROBADO`, `monto_centavos=2000`).
  - `inventario.comandos.dlq` conservó el mensaje descartado (`1`), mientras `inventario.comandos` quedó vacía (`0`).
- **Verificación automática del script:** `fallos=0` (`P06 OK`).

## Conclusión

**P06 aprobada.** Los mensajes no procesables se aíslan de inmediato en `inventario.comandos.dlq` mediante `nack` sin reencolar ni consumir ciclos de reintento, preservando la trazabilidad en `x-death` y sin bloquear el procesamiento normal de pedidos posteriores.
