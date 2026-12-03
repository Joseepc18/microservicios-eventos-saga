# Evidencia P10 · Servicio Go detenido y recuperación

- **Script:** [`scripts/p10-go-caido.sh`](../../../scripts/p10-go-caido.sh).
- **Salida y trazas:** [salida.txt](salida.txt) y [logs-saga.txt](logs-saga.txt).
- **Respuestas originales:** [primera caída](http-go-caido-1.json),
  [segunda caída](http-go-caido-2.json) y [recuperación](http-recuperado.json).
- **Ejecución:** `2026-12-03 23:51:53 UTC`, proyecto `issue10-p10-limpio`, revisión base
  `fddc80c` y scripts de esta rama. P10 fue la primera prueba sobre volúmenes nuevos.

## Resultado esperado

Al detener únicamente `servicio-pagos`, Gateway y las consultas de pedidos deben seguir
respondiendo. Dos solicitudes de creación deben devolver `503` con un error de pagos y
sin escribir pedido, mensajes, reserva, cobro ni modificar stock o saldo. Al iniciar Go,
Java debe recuperar la conexión sin reiniciarse y completar un único pedido coherente.

## Resultado obtenido

- Go quedó `exited`, mientras Gateway y el listado de pedidos respondieron `200`.
- Las dos creaciones con Go detenido devolvieron `503`: la primera en `2.419971 s`
  (`sin respuesta en 2000 ms (timeout)`) y la segunda en `0.059699 s` (`sin conexión`).
  Ambas identificaron el servicio de pagos y no crearon pedidos, mensajes, reservas ni
  cobros. Stock `100000` y saldo `1000000` permanecieron intactos.
- Tras iniciar Go, la primera solicitud de recuperación devolvió `202` en `0.304975 s`.
  El pedido `1`, producto `6`, con `correlationId=933dcbf2-14ae-49ae-84f0-ccdcb70d13cd`,
  terminó `CONFIRMADO`: una reserva de dos unidades, un cobro de `2000` centavos,
  stock `99998` y saldo `998000`, sin transiciones duplicadas.
- Las marcas `StartedAt` de Gateway, pedidos y ambas instancias de productos no cambiaron;
  solo Go tuvo un nuevo arranque. Los logs reales muestran su respuesta gRPC y el uso
  de esta por Java después de la recuperación. Al terminar, los diez contenedores
  estaban saludables.
- **Verificación automática:** `comprobaciones fallidas=0`, código de salida `0` (`P10 OK`).

## Conclusión

**P10 aprobada.** La indisponibilidad de Go se trató como un fallo de dependencia y Java
recuperó la comunicación automáticamente, conservando el estado coherente durante la caída
y aplicando los efectos una sola vez al recuperarse.

El script solo repite solicitudes de recuperación después de comprobar
que un `503` no creó efectos; nunca repite un `202`. `EXIT`, `INT` y `TERM` restauran Go si
se abandona la prueba mientras está detenido. Una dependencia ajena inestable o cualquier
aserción fallida produce una conclusión `P10 FALLA` y código distinto de cero.

## Repetir

Ejecutar `bash scripts/p10-go-caido.sh` con diez contenedores saludables. Admite cantidad
`1..100` (predeterminada `2`), crea su propio producto y medio de pago, y puede ser la primera
prueba de un entorno limpio. La preparación está en el [README principal](../../../README.md#reproducir-la-issue-10-desde-un-entorno-limpio).
