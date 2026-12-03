# Evidencia P01 · Flujo exitoso completo de la Saga

- **Script:** [`scripts/p01-flujo-exitoso.sh`](../../../scripts/p01-flujo-exitoso.sh)
- **Salida completa:** [salida.txt](salida.txt)
- **Logs correlacionados:** [logs-saga.txt](logs-saga.txt)
- **Ejecución:** `2026-12-03 22:32:30 UTC` desde un entorno limpio con Docker Compose (`10` contenedores saludables, volúmenes nuevos).

## Resultado esperado

Al enviar `POST /api/pedidos` con un producto válido y un medio de pago activo con saldo (`mp-demo-1`, 2 unidades a `10.00` = `20.00` / `2000` centavos):

1. `servicio-pedidos` valida el medio de pago por gRPC contra `servicio-pagos`, guarda el pedido en `PENDIENTE` junto con el comando `inventario.comando.reservar` en `outbox` y responde `202`.
2. La Saga avanza por RabbitMQ a `INVENTARIO_RESERVADO` (`servicio-productos` reserva 2 unidades y publica `inventario.evento.reservado`) y luego a `CONFIRMADO` (`servicio-pagos` aprueba el cobro de `2000` centavos y publica `pago.evento.aprobado`).
3. Todas las filas de `outbox` quedan marcadas como enviadas (`enviado_en IS NOT NULL`), cada mensaje aparece registrado en `mensaje_procesado`, el stock baja en `2` unidades, el saldo de `mp-demo-1` baja en `2000` centavos y el mismo `correlationId` aparece en los logs de los tres servicios.

## Resultado obtenido

- **Solicitud inicial:** `POST /api/pedidos` respondió `202` (`0,60 s`) con `pedidoId=1`, `estado=PENDIENTE`, `total=20.00` y `correlationId=31db0deb-9293-4f2c-8695-ff9167d56b03`.
- **Estado final (`GET /api/pedidos/1?consistencia=fuerte`):** `CONFIRMADO` (`motivo=null`).
- **Transiciones en `pedidos_db.pedido_transicion`:** 3 filas exactas (`NULL -> PENDIENTE`, `PENDIENTE -> INVENTARIO_RESERVADO`, `INVENTARIO_RESERVADO -> CONFIRMADO`).
- **Eventos y Outbox (todos con `enviado_en IS NOT NULL`):**
  - `pedidos_db.outbox`: `inventario.comando.reservar` (`ec0cea36-...`), `pago.comando.procesar` (`075662a0-...`).
  - `productos_db`: procesó `inventario.comando.reservar` y envió `inventario.evento.reservado` (`dcc67931-...`).
  - `pagos_db`: procesó `pago.comando.procesar` y envió `pago.evento.aprobado` (`3f58a6f9-...`).
  - `pedidos_db.mensaje_procesado`: registró `inventario.evento.reservado` y `pago.evento.aprobado`.
- **Efecto persistido:**
  - `productos_db`: stock del producto 6 pasó de `100000` a `99998`; 1 fila en `reserva_inventario` (`RESERVADA`, `cantidad=2`).
  - `pagos_db`: saldo de `mp-demo-1` pasó de `5000000` a `4998000` centavos; 1 fila en `cobro` (`APROBADO`, `monto_centavos=2000`).
- **Trazabilidad:** `logs-saga.txt` recoge el mismo `correlationId` en `servicio-pedidos` (validación gRPC, Saga y outbox), `servicio-productos-1` (reserva y outbox) y `servicio-pagos` (validación gRPC y cobro confirmado).
- **Verificación automática del script:** `fallos=0` (`P01 OK`).

## Conclusión

**P01 aprobada.** El flujo completo síncrono (REST + gRPC) y asíncrono (Saga orquestada con RabbitMQ y Transactional Outbox) recorre las tres transiciones esperadas y persiste el pedido, el descuento de stock y el descuento de saldo de forma consistente entre las tres bases de datos.
