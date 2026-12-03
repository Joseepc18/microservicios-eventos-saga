# Evidencia P05 · Reintentos limitados y recuperación

- **Script:** [`scripts/p05-reintentos.sh`](../../../scripts/p05-reintentos.sh).
- **Evidencias originales:** [salida.txt](salida.txt) y [logs-saga.txt](logs-saga.txt).
- **Ejecución:** `2026-12-03 23:27:17 UTC`, proyecto `issue10-verificacion`, con diez
  contenedores saludables y volúmenes nuevos. Fue la primera prueba de ese entorno.
- **Código de negocio:** revisión base `fddc80c`; scripts de esta rama de la issue #10.

## Resultado esperado

1. Un medio propio con `fallos_transitorios=2` valida por gRPC y permite crear el pedido
   (`202 PENDIENTE`). El cobro falla dos veces, espera la cola `.retry` con TTL de 5 s y
   termina aprobado en la tercera entrega. Reserva y cobro deben aplicarse una sola vez.
2. Con otro medio propio configurado con diez fallos, el consumidor debe limitarse a tres
   reintentos: cuatro entregas contando la inicial. El comando debe llegar a `pagos.comandos.dlq`
   sin crear cobro, mensaje procesado ni respuesta de pago, y sin descontar saldo.
3. Tras corregir ese medio y reenviar el comando original desde Outbox, el pedido debe llegar
   a `CONFIRMADO`, conservando el `eventId` y produciendo un único cobro.

## Resultado obtenido

- **Recuperación automática:** pedido `1`, producto `6`, `correlationId=279439db-7304-47e5-b7fe-d337fc0da055`.
  Se registraron exactamente dos fallos y reintentos `1/3` y `2/3`, sin un tercero ni llegada
  a DLQ. Terminó `CONFIRMADO`, con un cobro aprobado de `2000` centavos. Stock `100000 → 99998`
  y saldo `1000000 → 998000`, sin duplicados en el historial ni en el registro de procesados.
- **Límite:** pedido `2`, producto `7`, `correlationId=f60c2609-02da-4297-a7d5-7cd67e839236`.
  Quedaron cuatro fallos en `intento_cobro`, tres reintentos en logs y una derivación a DLQ.
  La cola pasó de `0` a `1` mensajes. Antes de corregir la causa había cero cobros, cero
  procesados exitosos y cero eventos de pago; el saldo seguía en `1000000`. La Saga quedó
  en `INVENTARIO_RESERVADO`, esperando a su participante, según el diseño sin timeout.
- **Recuperación asistida:** se cambió únicamente el medio creado por esta prueba a cero
  fallos y se puso `enviado_en=NULL` en su comando original de pedidos. El
  `eventId=45b66f7a-427a-4645-8a88-5eb42da1afb3` no cambió. El pedido terminó `CONFIRMADO`
  con un cobro, un procesado exitoso, un evento de aprobación y los mismos descuentos únicos.
- **Verificación automática:** `comprobaciones fallidas=0`, código de salida `0` (`P05 OK`).

## Conclusión

**P05 aprobada.** Los fallos transitorios convergen automáticamente, los persistentes tienen
un límite real de reintentos y se conservan en DLQ. Corregir la causa y reenviar el mismo
comando permite recuperar el pedido sin duplicar efectos. La copia agotada queda en DLQ
para inspección; el script no purga colas ni publica eventos de éxito fabricados.

## Repetir

Desde la raíz, con el sistema saludable, ejecutar `bash scripts/p05-reintentos.sh`.
El parámetro opcional es la cantidad (`1..100`, predeterminada `2`). El script crea productos
y medios únicos y toma el tamaño inicial de la DLQ como referencia. Debe ejecutarse sin
otras pruebas o solicitudes concurrentes al mismo proyecto. La preparación de un entorno
independiente con volúmenes nuevos está en el [README principal](../../../README.md#reproducir-la-issue-10-desde-un-entorno-limpio).
