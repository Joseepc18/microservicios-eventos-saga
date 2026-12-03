# Servicio de pagos: Go, PostgreSQL y gRPC

Implementa la issue #6. Es dueño de `pagos_db` y expone `pagos.v1.ValidacionPagos/ValidarMedioPago`.
El contrato fuente es [`../proto/pagos/v1/pagos.proto`](../proto/pagos/v1/pagos.proto).

La validación comprueba existencia, estado activo y límite por operación. **No comprueba ni
descuenta saldo.** El cobro por RabbitMQ, el consumo de los fallos simulados, Outbox y la
idempotencia son de la issue #7. La llamada desde pedidos pertenece a la issue #4.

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

Los últimos dos **superan la validación** si el monto está dentro del límite: su comportamiento
especial se aplica al cobrar, en #7. El monto cero se admite para productos gratuitos.

Las migraciones SQL de `internal/persistencia/migraciones/` se incluyen en el binario y se
registran en `schema_migrations`. Un bloqueo transaccional impide aplicar dos veces una migración
en arranques simultáneos; el checksum detecta cambios sobre una migración ya aplicada.
Reiniciar no restaura saldos ni datos de ejemplo. Para evolucionar el esquema se agrega otra
migración, sin editar las anteriores. El esquema se instala también sobre un volumen existente
que ya tenga `pagos_db` y `pagos_app`; no hay que borrar los volúmenes.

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

Para probar también migraciones y repositorio con PostgreSQL real, desde la raíz:

```bash
docker compose up -d --wait primary
docker compose -f docker-compose.yml -f servicio-pagos/compose.pruebas.yml run --rm --build --no-deps servicio-pagos
```

El archivo adicional selecciona la etapa de pruebas del Dockerfile y reutiliza las variables
de conexión y la red del servicio. `run --rm` elimina el contenedor de pruebas al terminar;
no sustituye ni detiene el servidor de pagos. Ambos comandos funcionan en Bash y PowerShell.

Cada prueba de PostgreSQL usa y elimina su propio esquema temporal en `pagos_db`, con el rol
`pagos_app`. Se verifican migraciones repetidas y concurrentes, preservación del saldo,
checksums, datos iniciales, restricciones e importes mayores a 32 bits. Sin
`PAGOS_TEST_POSTGRES=1` estas cuatro pruebas se omiten; las de reglas y gRPC siempre se ejecutan.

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
