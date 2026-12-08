# Servicio de pagos: Go, PostgreSQL y gRPC

Implementa las issues #6 y #7. Es dueño de `pagos_db`, expone `pagos.v1.ValidacionPagos/ValidarMedioPago`
y procesa cobros simulados por RabbitMQ con Outbox y consumo idempotente.
El contrato fuente es [`../proto/pagos/v1/pagos.proto`](../proto/pagos/v1/pagos.proto).

La validación comprueba existencia, estado activo y límite por operación. **No comprueba ni
descuenta saldo.** El consumidor de `pagos.comandos` comprueba el saldo al cobrar y publica
el resultado por Outbox. `servicio-pedidos` invoca esta validación por gRPC antes de iniciar la Saga.

## Ejecutar

Desde la raíz, con `.env` configurado como explica el README principal:

```bash
docker compose up -d --build --wait
docker compose ps servicio-pagos
docker compose logs servicio-pagos
docker compose exec -T servicio-pagos /app/servidor healthcheck
```

Se publica gRPC en `127.0.0.1:9090` (HTTP/2 sin TLS, entorno de laboratorio).
Dentro de Compose se usa `servicio-pagos:9090`, sin Eureka ni ruta en el Gateway.
El contenedor está en `red_datos` y `red_mensajeria`, y solo depende de `primary`.
RabbitMQ no interviene en la validación ni en la salud.

| Variable | Valor en Compose | Uso |
|---|---|---|
| `PAGOS_GRPC_PORT` | `9090` | Puerto publicado en el host; configurable en `.env` |
| `GRPC_PORT` | `9090` | Puerto interno del servidor y del healthcheck |
| `PGHOST` / `PGPORT` | `primary` / `5432` | PostgreSQL primario |
| `PGDATABASE` / `PGUSER` | `pagos_db` / `pagos_app` | Base y rol propios |
| `PGPASSWORD` | `${PAGOS_DB_PASSWORD}` | Clave del rol, solo en `.env` |
| `PGSSLMODE` | `disable` | Red interna del laboratorio |
| `RABBITMQ_HOST` / `RABBITMQ_PORT` | `rabbitmq` / `5672` | Broker AMQP |
| `RABBITMQ_USER` / `RABBITMQ_PASSWORD` | Variables del `.env` | Usuario del broker; se reciben sin registrarse en logs |

El proceso corre sin privilegios, con hasta cinco conexiones y timeout de conexión de 2 s.
Al iniciar aplica sus migraciones antes de aceptar gRPC. La consulta de validación tiene
timeout de 1 s y respeta una cancelación o deadline menor del cliente Java (2 s).
El healthcheck usa el protocolo estándar `grpc.health.v1.Health/Check` y comprueba PostgreSQL;
responde `NOT_SERVING` si no puede conectarse. Al recuperar la base vuelve a `SERVING`.
El cierre por SIGTERM espera las llamadas en curso hasta 5 s.

## Datos y migraciones

La tabla `medio_pago` guarda identificador, `activo`, `limite_centavos`, `saldo_centavos` y
`fallos_transitorios`. Los importes son enteros de 64 bits y no pueden ser negativos.

| Medio de pago | Activo | Límite (centavos) | Saldo (centavos) | Fallos transitorios de cobro |
|---|---|---:|---:|---:|
| `mp-demo-1` | Sí | 1000000 | 5000000 | 0 |
| `mp-inactivo` | No | 1000000 | 5000000 | 0 |
| `mp-sin-saldo` | Sí | 1000000 | 0 | 0 |
| `mp-fallo-transitorio` | Sí | 1000000 | 5000000 | 2 |

Los últimos dos **superan la validación** si el monto está dentro del límite. Al cobrar,
`mp-sin-saldo` se rechaza sin cambios de saldo; `mp-fallo-transitorio` falla los dos primeros
intentos de cada pedido y permite el tercero. El monto cero se admite para productos gratuitos.

Las migraciones SQL de `internal/persistencia/migraciones/` se incluyen en el binario y se
registran en `schema_migrations`. Un bloqueo transaccional impide aplicar dos veces una migración
en arranques simultáneos; el checksum detecta cambios sobre una migración ya aplicada.
Reiniciar no restaura saldos ni datos de ejemplo. Para evolucionar el esquema se agrega otra
migración, sin editar las anteriores. El esquema se instala también sobre un volumen existente
que ya tenga `pagos_db` y `pagos_app`; no hay que borrar los volúmenes.

## Cobros por mensajería

El servicio declara la topología completa de [la Saga](../docs/diseno-eventos.md#topología):
`saga.exchange` (topic), `saga.dlx` (direct), las tres colas de trabajo y sus colas `.retry`
y `.dlq`, con los mismos argumentos que Java. Solo consume `pagos.comandos`, con ACK manual
y prefetch 1. Usa el `tipo` del cuerpo, no la routing key, porque el reintento llega por el
exchange predeterminado.

El comando tiene el sobre común (`eventId`, `tipo`, `fecha`, `correlationId`, `datos`), con
`tipo=pago.comando.procesar` y datos `pedidoId`, `medioPagoId`, `montoCentavos`. Los identificadores
del sobre son UUID, la fecha lleva zona ISO 8601 y los importes son enteros JSON de 64 bits.
Se rechazan montos negativos, campos ausentes, tipos incorrectos y comandos desconocidos.

Una transacción en el primario registra el `eventId`, verifica el cobro por `pedidoId`, bloquea
el medio de pago, comprueba sus reglas y guarda el resultado junto con el evento en `outbox`.
El saldo se descuenta solo al aprobar. La clave única de `cobro.pedido_id` y un bloqueo por
pedido evitan cobros repetidos aunque un duplicado tenga otro `eventId`. Distintos pedidos
que compiten por un mismo saldo tampoco pueden sobregirarlo. El ACK se envía después del commit.

| Resultado | Evento | Datos |
|---|---|---|
| Aprobado | `pago.evento.aprobado` | `pedidoId`, `cobroId` |
| Rechazado (sin saldo, inexistente, inactivo o sobre límite) | `pago.evento.rechazado` | `pedidoId`, `motivo` |

Cada respuesta tiene un `eventId` nuevo y conserva el `correlationId` del comando. El despachador
consulta el outbox cada segundo, con `FOR UPDATE SKIP LOCKED`, y marca cada fila como enviada
solo después de publisher confirm y de comprobar que `mandatory` no la devolvió por falta
de ruta. Los mensajes son persistentes, `application/json` y con `message_id=eventId`.
Si publicar tuvo éxito pero falló guardar la marca, se reenvían el mismo cuerpo y `eventId`.

Un fallo transitorio se copia a `pagos.comandos.retry` con `x-intentos` incrementado y se espera
confirmación antes de hacer ACK del original. La cola tiene TTL de 5 s y vuelve a `pagos.comandos`.
Hay hasta **tres reintentos** (cuatro entregas contando la inicial). Un mensaje no procesable
o un fallo persistente tras esos intentos va a `pagos.comandos.dlq`. Si no se puede confirmar
la copia del reintento, se pausa 5 s y se reencola el original; luego se reconstruye la conexión.
Un rechazo de negocio es un resultado normal: no se reintenta ni va a DLQ.

Los fallos simulados se guardan por pedido en `intento_cobro`. Solo avanza ese contador en un
intento simulado fallido; no quedan mensaje procesado, cobro ni evento, y el saldo no cambia.
El contador no se reinicia al reiniciar el servicio. No se consume durante la validación gRPC.

### Verificar mensajes y recuperación

Al crear un pedido por el Gateway (`POST /api/pedidos`), `servicio-pedidos` valida el medio de pago
por gRPC, `servicio-productos` reserva inventario y `servicio-pagos` procesa el cobro automáticamente.
La colección [`requests/pagos.http`](../requests/pagos.http) recorre aprobación, rechazos gRPC,
compensación y reintentos con un producto propio. Para comprobar duplicados o mensajes no
procesables están [P04](../scripts/p04-duplicado-event-id.sh) y
[P06 (DLQ de inventario)](../scripts/p06-mensaje-dlq.sh);
[P05](../scripts/p05-reintentos.sh) también comprueba el agotamiento de reintentos de pagos.
Los duplicados, reintentos y DLQ también se prueban en un vhost aislado en la suite de integración.

```bash
docker compose exec -T rabbitmq rabbitmqctl list_queues name messages consumers
docker compose exec -T primary sh -c 'psql -U "$POSTGRES_USER" -d pagos_db -c "SELECT pedido_id, estado, motivo, monto_centavos FROM cobro ORDER BY id;"'
docker compose exec -T primary sh -c 'psql -U "$POSTGRES_USER" -d pagos_db -c "SELECT tipo, event_id, enviado_en FROM outbox ORDER BY id;"'
docker compose logs servicio-pagos
```

El consumidor y el despachador se ejecutan separados de gRPC. Una caída de RabbitMQ no afecta
la salud ni la validación: se reintenta conectar cada 2 s y se reconstruyen los canales y la
topología. El outbox conserva los pendientes y las entregas sin ACK vuelven a la cola.

```bash
docker compose stop rabbitmq
docker compose exec -T servicio-pagos /app/servidor validar --medio mp-demo-1 --monto 1250
docker compose exec -T servicio-pagos /app/servidor healthcheck
docker compose start rabbitmq
docker compose logs --since 1m servicio-pagos
```

Los logs deben volver a indicar `Mensajería de pagos conectada` sin reiniciar pagos. La salud
sí depende de PostgreSQL, porque se necesita para validar y cobrar. Las colas, cobros, registros
de idempotencia y outbox se conservan; la limpieza de históricos queda fuera de este laboratorio.

### Seguir un cobro por pedido y correlación

Copiar el `id` y `correlationId` del pedido creado por REST. El primero relaciona el pedido con
su cobro; la correlación permite seguir gRPC y los mensajes de la misma Saga. Cada mensaje
tiene además su propio `eventId`, que no debe confundirse con el `id` o `correlationId`
del pedido ni regenerarse al reenviar una entrega duplicada.

Desde la raíz, sustituir `1` por ese `id`. Las consultas son de diagnóstico administrativo;
los servicios siguen accediendo solo a su propia base y con su propio rol:

```bash
docker compose exec -T primary sh -c 'psql -U "$POSTGRES_USER" -d pagos_db -c "SELECT pedido_id, estado, motivo, monto_centavos, correlation_id FROM cobro WHERE pedido_id=1;"'

docker compose exec -T primary sh -c 'psql -U "$POSTGRES_USER" -d pagos_db -c "SELECT pedido_id, fallos FROM intento_cobro WHERE pedido_id=1;"'

docker compose exec -T primary sh -c 'psql -U "$POSTGRES_USER" -d pagos_db -c "SELECT event_id, tipo, correlation_id, procesado_en FROM mensaje_procesado ORDER BY procesado_en;"'

docker compose exec -T primary sh -c 'psql -U "$POSTGRES_USER" -d pagos_db -c "SELECT tipo, event_id, correlation_id, enviado_en FROM outbox ORDER BY id;"'

# Reemplazar el UUID por el correlationId real (en PowerShell: Select-String en lugar de grep).
docker compose logs --no-log-prefix servicio-pedidos servicio-productos-1 servicio-productos-2 servicio-pagos | grep 'UUID_DEL_PEDIDO'
```

| Caso terminado | Qué comprobar en `pagos_db` y en el pedido |
|---|---|
| Aprobación | Un `cobro` `APROBADO`, saldo descontado una vez y `pago.evento.aprobado` enviado; pedido `CONFIRMADO` |
| Saldo insuficiente | Un `cobro` `RECHAZADO`, saldo intacto y `pago.evento.rechazado` enviado; pedido `RECHAZADO` tras compensar |
| Dos fallos simulados | `intento_cobro.fallos=2` y, después de las esperas, un solo cobro aprobado; los intentos no descuentan saldo |
| Rechazo gRPC o Go caído antes de crear | No hay pedido ni cobro ni Outbox nuevo de esa solicitud; `422` o `503` respectivamente |

`mensaje_procesado` registra el **comando entrante**; `outbox` contiene una **respuesta** con
otro `eventId` y la misma correlación. Un `enviado_en` no nulo indica confirmación de publicación,
no que pedidos haya consumido el evento. Durante un fallo transitorio el contador puede existir
sin cobro ni mensaje procesado exitoso: eso permite reintentar sin registrar un cobro falso.

Si se alcanza la DLQ, revisar el error, `x-intentos` y `x-death` sin eliminar el mensaje
([inspección de RabbitMQ](../requests/README.md#rabbitmq-colas-consumidores-y-dlq)). Corregir
la causa antes de reenviar el comando; no publicar un `pago.evento.aprobado` manual para cerrar
el pedido. El servicio no redespacha la DLQ automáticamente y la Saga no tiene timeout.
P05 documenta una [recuperación asistida](../docs/evidencias/P05/README.md) desde el Outbox
original, conservando el `eventId` y sin purgar la copia de diagnóstico de la DLQ.

## Invocar gRPC y reproducir los rechazos

El binario incluye un cliente que realiza una llamada gRPC real al mismo servidor. Desde la
raíz, estos comandos sirven en Bash y PowerShell, sin instalar Go, protoc ni grpcurl:

```bash
# Válido: valido=true, motivo=MOTIVO_RECHAZO_NO_ESPECIFICADO
docker compose exec -T servicio-pagos /app/servidor validar --medio mp-demo-1 --monto 1250 --correlation-id revision-6

# Inexistente: valido=false, motivo=MOTIVO_RECHAZO_MEDIO_PAGO_INEXISTENTE
docker compose exec -T servicio-pagos /app/servidor validar --medio mp-inexistente --monto 1250

# Inactivo: valido=false, motivo=MOTIVO_RECHAZO_MEDIO_PAGO_INACTIVO
docker compose exec -T servicio-pagos /app/servidor validar --medio mp-inactivo --monto 1250

# Supera el límite: valido=false, motivo=MOTIVO_RECHAZO_MONTO_SUPERA_LIMITE
docker compose exec -T servicio-pagos /app/servidor validar --medio mp-demo-1 --monto 1000001

# Ambos válidos en esta fase, sin cobrar ni consumir fallos
docker compose exec -T servicio-pagos /app/servidor validar --medio mp-sin-saldo --monto 1250
docker compose exec -T servicio-pagos /app/servidor validar --medio mp-fallo-transitorio --monto 1250
```

Un rechazo de negocio usa estado gRPC `OK` con `valido=false`. Una solicitud sin identificador,
con más de 64 caracteres o monto negativo recibe `INVALID_ARGUMENT`. Un fallo de PostgreSQL
recibe `UNAVAILABLE`; la cancelación y el timeout se propagan como `CANCELLED` y
`DEADLINE_EXCEEDED`. No se devuelve éxito si no se pudo consultar la base.
El `correlationId`, el monto y el resultado aparecen en logs JSON.

El cliente `validar` imprime JSON con ambos campos, por ejemplo
`{"valido":true,"motivo":"MOTIVO_RECHAZO_NO_ESPECIFICADO"}`. Su código de salida es `0`
para cualquier respuesta de negocio, incluso `valido=false`: no usar solo el código de salida
para decidir si el medio es válido. Una llamada con `--monto -1` devuelve `InvalidArgument`
y código `1`; un fallo de conexión también termina con `1`.

Con grpcurl instalado, desde la raíz del repositorio (Bash):

```bash
grpcurl -plaintext -import-path proto -proto pagos/v1/pagos.proto \
  -d '{"medioPagoId":"mp-demo-1","montoCentavos":1250,"correlationId":"revision-6"}' \
  127.0.0.1:9090 pagos.v1.ValidacionPagos/ValidarMedioPago
```

Se suministra el `.proto`: no hace falta habilitar reflection. La opción `--direccion` del cliente
incluido permite verificar desde otro contenedor, por ejemplo `--direccion servicio-pagos:9090`.

## Pruebas

Con Go 1.27, desde `servicio-pagos/`:

```bash
go test ./...
go vet ./...
```

El código generado se versiona para que `go test ./...` funcione desde un checkout limpio.
Las pruebas de validación cruzan el transporte gRPC con `bufconn`: todos los motivos,
límites exactos, monto cero, importes de 64 bits, falta de saldo, medio transitorio,
entradas inválidas, fallo de base, timeout y cancelación.

Para probar también PostgreSQL, RabbitMQ y el detector de carreras, desde la raíz:

```bash
docker compose -f docker-compose.yml -f servicio-pagos/compose.pruebas.yml run --rm --build servicio-pagos
# Al terminar, retirar solo el broker de pruebas:
docker compose -f docker-compose.yml -f servicio-pagos/compose.pruebas.yml rm -sfv rabbitmq-pruebas
```

El archivo adicional selecciona la etapa de pruebas, levanta un `rabbitmq-pruebas` sin puertos
publicados y reutiliza el rol de pagos para crear esquemas temporales. Cada prueba AMQP usa un
vhost propio y lo elimina al terminar. `run --rm` elimina el contenedor de pruebas; no sustituye
ni detiene el servidor de pagos o su broker. Los comandos funcionan en Bash y PowerShell.

Cada prueba de PostgreSQL usa y elimina su propio esquema temporal en `pagos_db`, con el rol
`pagos_app`. Se verifican migraciones repetidas y concurrentes, preservación del saldo,
checksums, datos iniciales, restricciones e importes mayores a 32 bits, además de cobros
concurrentes, idempotencia por mensaje/pedido, rechazos, fallos simulados y atomicidad del outbox.
RabbitMQ real comprueba la topología, `mandatory`, persistencia, comandos duplicados, dos fallos
transitorios, agotamiento tras tres reintentos, DLQ y reconexión al cerrar la conexión del consumidor.
La suite tarda al menos 25 s por los TTL reales de 5 s. Sin `PAGOS_TEST_POSTGRES=1` o
`PAGOS_TEST_RABBITMQ=1`, las pruebas de esas dependencias se omiten; las de reglas, gRPC,
validación del JSON y decisiones de ACK/reintento/DLQ siempre se ejecutan.

## Regenerar el contrato

Docker regenera desde el `.proto` en cada construcción. Se fijan `protoc-gen-go` v1.36.12 y
`protoc-gen-go-grpc` v1.6.2. Para actualizar los archivos del checkout sin instalar protoc:

```bash
docker build --target generacion -f servicio-pagos/Dockerfile -t servicio-pagos-generacion:local .
docker create --name pagos-generacion servicio-pagos-generacion:local
docker cp pagos-generacion:/workspace/servicio-pagos/gen/. servicio-pagos/gen/
docker rm pagos-generacion
```

Con `protoc` y esos plugins instalados, desde `servicio-pagos/`: `sh scripts/generar-proto.sh`.
