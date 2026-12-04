# Evidencia P07 · Compensación del inventario por cobro rechazado

- **Script:** [`scripts/p07-compensacion.sh`](../../../scripts/p07-compensacion.sh).
- **Salida y trazas reales:** [salida.txt](salida.txt) y [logs-saga.txt](logs-saga.txt).
- **Ejecución:** `2026-12-03 23:48:45 UTC`, proyecto `issue10-p07-limpio`, revisión base
  `fddc80c` y scripts de esta rama. P07 fue la primera prueba sobre volúmenes nuevos.

## Resultado esperado

Un medio activo, dentro de su límite pero con saldo cero, debe superar la validación gRPC.
Después del `202`, inventario reserva dos unidades y el cobro se rechaza por falta de saldo.
Pedidos debe solicitar la liberación, terminar en `RECHAZADO` y conservar el motivo.
La reserva queda `LIBERADA`, el stock vuelve al valor inicial y el saldo permanece en cero.

## Resultado obtenido

- Pedido `1`, producto `6`, `correlationId=74393976-b2aa-4ec5-8063-4b21929f8199`.
  `POST /api/pedidos` respondió `202 PENDIENTE` y el estado final fue `RECHAZADO`, con
  motivo `Saldo insuficiente`.
- El historial registró exactamente `PENDIENTE → INVENTARIO_RESERVADO → COMPENSANDO → RECHAZADO`.
- Hubo una única reserva de dos unidades, finalmente `LIBERADA`. El stock volvió a `100000`
  y el saldo siguió en `0`; se guardó un único cobro `RECHAZADO` de `2000` centavos.
- Pedidos publicó reserva, cobro y liberación; inventario publicó reservado y liberado;
  pagos publicó rechazado. Todos los Outbox quedaron enviados para esa correlación.
- Los registros de procesados tuvieron los conteos esperados: pedidos `3`, inventario `2`
  y pagos `1`. Los logs muestran la validación gRPC, una reserva y una liberación.
- **Verificación automática:** `comprobaciones fallidas=0`, código de salida `0` (`P07 OK`).

## Conclusión

**P07 aprobada.** El rechazo de negocio activa la compensación y deja pedido, inventario y saldo coherentes.
La reserva y su liberación ocurren por el sistema real de mensajes, sin intervenir el estado
de la Saga ni simular respuestas de los participantes.

## Repetir

Con el entorno saludable: `bash scripts/p07-compensacion.sh`. Admite una cantidad `1..100`
(predeterminada `2`) y crea su propio producto y medio sin saldo. Puede ejecutarse como
primera prueba de un entorno limpio; no depende de P05 ni de P01. Para conservar estas
evidencias al repetir, usar `EVIDENCIAS_DIR=target/repeticion bash scripts/p07-compensacion.sh`.
