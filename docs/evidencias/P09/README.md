# Evidencia P09 · Llamada gRPC real entre Java y Go

- **Script:** [`scripts/p09-grpc.sh`](../../../scripts/p09-grpc.sh).
- **Evidencias:** [salida.txt](salida.txt), [logs-saga.txt](logs-saga.txt) y respuestas
  [válida](http-valido.json), [inexistente](http-inexistente.json),
  [inactiva](http-inactivo.json) y [sobre límite](http-limite.json).
- **Ejecución:** `2026-12-03 23:50:11 UTC`, proyecto `issue10-p09-limpio`, revisión base
  `fddc80c` y scripts de esta rama. P09 fue la primera prueba sobre volúmenes nuevos.

## Resultado esperado

Java debe llamar al servidor Go con el monto en centavos y el `correlationId` del pedido.
Una respuesta válida permite persistir la Saga y devolver `202`; las respuestas negativas
deben usarse para devolver `422` sin guardar pedido, Outbox, mensajes, reserva ni cobro.

## Resultado obtenido

| Caso real | Respuesta de Go registrada en logs | Resultado HTTP y persistencia |
|---|---|---|
| Medio válido, `1000` centavos | `valido=true` | `202`, pedido `CONFIRMADO` y un cobro |
| Medio inexistente | `MEDIO_PAGO_INEXISTENTE` | `422`, sin efectos |
| Medio inactivo | `MEDIO_PAGO_INACTIVO` | `422`, sin efectos |
| Monto de `2000` con límite `1500` | `MONTO_SUPERA_LIMITE` | `422`, sin efectos |

El pedido válido fue `1`, producto `6`, con
`correlationId=6f4330c4-0d23-44a0-8b09-d1139ff48728`. Las correlaciones de rechazo fueron
`a1d6e732-703e-4e0d-9e00-380f6c7faf55` (inexistente),
`2247f9bf-6a7d-4923-a615-0bfd66b65b5e` (inactivo) y
`6fdd01be-b2f8-48fe-b1e6-9037b058afbf` (límite).

Para cada caso se contrastan los logs de `PagosClient` y del servidor Go por el mismo
`correlationId`; en el válido se comprueba también que coincida con el cuerpo HTTP.
El monto positivo se verifica tanto en logs (`1000`) como en el total persistido.
Los rechazos no agregan filas en los Outbox o registros de procesados de las tres bases.
Solo permanece el pedido válido del producto de prueba, con stock `99999`, saldo válido
`9000` y saldo inactivo `10000`.

**Verificación automática:** `comprobaciones fallidas=0`, código de salida `0` (`P09 OK`).

## Conclusión

**P09 aprobada.** Las solicitudes atraviesan REST y gRPC con servidores reales. La respuesta de Go se usa
antes de iniciar la transacción de la Saga: permite continuar o se transforma en el rechazo
HTTP correspondiente. No se utiliza un servidor simulado ni se fabrica el resultado de Go.

## Repetir

Ejecutar `bash scripts/p09-grpc.sh` con el entorno saludable. Se crean productos y medios
propios y no se necesitan pedidos de otras pruebas. Consultar el [README principal](../../../README.md#reproducir-la-issue-10-desde-un-entorno-limpio)
para levantar un despliegue independiente desde cero.
