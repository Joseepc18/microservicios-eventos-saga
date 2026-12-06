# Arquitectura

> Las referencias a pruebas P01-P08 corresponden a la [actividad anterior](../actividad-anterior/README.md), no a las pruebas del reto actual.

## Componentes

| Componente | Cantidad | Responsabilidad |
|---|---|---|
| `discovery-server` (Eureka) | 1 | Registro y descubrimiento dinámico de servicios |
| `api-gateway` (Spring Cloud Gateway) | 1 | Punto de entrada HTTP y enrutamiento `lb://` |
| `servicio-productos` | 2 instancias | Catálogo e inventario de productos |
| `servicio-pedidos` | 1 instancia | Registro de pedidos y orquestación de la Saga |
| `servicio-pagos` (Go) | 1 instancia | Validación gRPC y cobros por mensajería con Outbox e idempotencia |
| PostgreSQL primario | 1 | Recibe todas las escrituras |
| PostgreSQL réplicas | 2 | Atienden las lecturas ordinarias |
| RabbitMQ | 1 | Broker de los mensajes de la Saga |

Eureka administra el descubrimiento de microservicios. No administra las réplicas PostgreSQL: el balanceo HTTP y la selección de conexiones a la base de datos son responsabilidades diferentes.

## Decisiones de diseño

1. **Dominio:** pedidos, productos y pagos. `servicio-pedidos` necesita el precio de `servicio-productos` (REST, por nombre lógico), valida el medio de pago contra `servicio-pagos` (gRPC) y coordina con ambos la reserva de inventario y el cobro (mensajería).
2. **Base de datos por servicio:** un único clúster PostgreSQL (1 primario + 2 réplicas) con una base lógica por servicio: `productos_db`, `pedidos_db` y `pagos_db`. Ningún servicio consulta las tablas de otro. Pagos usa el rol `pagos_app` y consulta el primario para validar.
3. **Enrutamiento de persistencia:** módulo común con `AbstractRoutingDataSource`. Escrituras al primario; lecturas ordinarias repartidas entre réplicas saludables; lecturas críticas posteriores a una escritura dirigidas al primario.
4. **Sin failover automático** del primario ni transacciones distribuidas (fuera del alcance de la actividad anterior).
5. **Stack:** Java 21, Spring Boot 3.x, Spring Cloud, Maven multi-módulo.

## Módulos, nombres lógicos y versiones

Proyecto Maven multi-módulo (`pom.xml` en la raíz). Los nombres lógicos de Eureka coinciden con `spring.application.name` y no deben cambiarse, porque las rutas `lb://` dependen de ellos.

| Módulo Maven | `spring.application.name` | Tipo |
|---|---|---|
| `discovery-server` | `discovery-server` | Aplicación (Eureka Server) |
| `api-gateway` | `api-gateway` | Aplicación (Gateway) |
| `servicio-productos` | `servicio-productos` | Aplicación |
| `servicio-pedidos` | `servicio-pedidos` | Aplicación |
| `persistence-routing` | — | Librería compartida (sin `main`) |

Versiones: Java 21, Spring Boot 3.5.16 y Spring Cloud 2025.0.3 (`2025.0.x` es el release train compatible con Spring Boot 3.5.x; la serie `2025.1.x` corresponde a Spring Boot 4). Paquete base: `ec.edu.upse.distribuidas`.

## Eureka: configuración y tiempos de detección

`discovery-server` corre en el puerto `8761` como servidor único (`register-with-eureka=false`, `fetch-registry=false`). Dashboard: `http://127.0.0.1:8761`. Registro en JSON: `http://127.0.0.1:8761/eureka/apps` (con el header `Accept: application/json`). Salud: `/actuator/health`.

Tiempos ajustados para que una caída sea visible durante la demo (los valores por defecto de Eureka son mucho mayores):

| Parámetro | Defecto | Valor |
|---|---|---|
| Latido del cliente (`lease-renewal-interval-in-seconds`) | 30 s | 5 s |
| Expiración de la instancia (`lease-expiration-duration-in-seconds`) | 90 s | 10 s |
| Evicción en el servidor (`eviction-interval-timer-in-ms`) | 60 s | 5 s |
| Caché de respuesta del servidor (`response-cache-update-interval-ms`) | 30 s | 3 s |
| Consulta del registro por el cliente (`registry-fetch-interval-seconds`) | 30 s | 5 s |
| Caché de instancias del LoadBalancer (`spring.cloud.loadbalancer.cache.ttl`) | 35 s | 5 s (gateway y pedidos) |

La autopreservación (`enable-self-preservation`) está desactivada. Cuando está activa, Eureka suspende la expulsión de instancias si las renovaciones caen por debajo de un umbral (por ejemplo, si cae a la vez un grupo grande de instancias). Se desactiva solo en este laboratorio para que el registro no conserve instancias muertas durante las demos; en producción se mantendría activada. Con una sola instancia caída la expulsión ocurre igualmente a los ~24 s, tanto con la autopreservación activa como desactivada (comprobado en la revisión).

**Medición:** al terminar de forma abrupta una instancia de `servicio-productos` (`docker compose kill`, sin darse de baja), Eureka la expulsó del registro a los ~24-27 s (tres corridas de P03: 24,5, 27,4 y 25,8 s). Una parada ordenada (`docker compose stop`) **no la retira de inmediato**: la instancia avisa a Eureka y queda marcada `DOWN` a los ~2 s, lo que basta para que el Gateway deje de usarla, pero sigue figurando en el registro hasta los ~25 s, cuando la retira la expiración del lease. No se investigó la causa.

**Por qué ~24 s y no 10 s:** la expiración configurada es de 10 s, pero Eureka la aplica con un margen adicional (en la práctica cerca del doble, ~20 s) y después espera al siguiente ciclo de evicción (hasta 5 s) y a la caché de respuesta (3 s). Ese margen es un comportamiento conocido de Eureka que no se verificó leyendo su código; los valores de ~24-27 s son los medidos.

**Ventana total hasta que el Gateway deja de enviar a la instancia caída** (peor caso): ~24 s del servidor + hasta 5 s de consulta del registro por el cliente + hasta 5 s de la caché del LoadBalancer, es decir, **~35 s**. En las tres corridas de P03 el Gateway dejó de elegir la instancia caída a los ~30 s. Durante esa ventana el Gateway puede seguir enviando solicitudes a la instancia caída; por eso se esperan errores transitorios, que se analizan en P03.

## Gateway: rutas y balanceo

`api-gateway` (puerto `8080`) es cliente de Eureka y el único punto de entrada. Las rutas usan nombres lógicos resueltos por Spring Cloud LoadBalancer (round-robin); no hay URLs fijas.

| Ruta externa | Destino | Se envía al servicio como |
|---|---|---|
| `/api/productos/**` | `lb://servicio-productos` | `/productos/**` |
| `/api/pedidos/**` | `lb://servicio-pedidos` | `/pedidos/**` |

- **Reintentos:** solo `GET` (idempotente), hasta 2 reintentos, con espera creciente (50–500 ms), ante `IOException`, timeout y cualquier respuesta `5xx`: el filtro `Retry` reintenta por defecto toda la serie `SERVER_ERROR` y la suma a los `statuses` configurados (`502`, `503` y `504`). Por eso un `GET` que falla con `500` por un error del servicio también se repite (se observó con el primario detenido: `GET /api/pedidos/1` devolvió `500` y `servicio-pedidos` registró 3 intentos con el mismo `X-Request-Id`). Los demás métodos (`POST`, `PUT` y `PATCH`) no se reintentan, para no duplicar escrituras. Mientras Eureka no expulsa una instancia caída, el reintento hace que el `GET` pase a la otra instancia.
- **Health-check del LoadBalancer:** el Gateway no espera a que Eureka expulse una instancia caída (~35 s en el peor caso, ver la sección de Eureka). Con `spring.cloud.loadbalancer.configurations: health-check`, consulta `/actuator/health` de cada instancia cada 2 s y solo elige las que responden; `refetch-instances` vuelve a pedir la lista a Eureka cada 5 s para incorporar las nuevas o recuperadas.
- **Errores transitorios esperados (P03):** sin health-check, los `GET` se recuperaban por reintento en su mayoría, pero no todos: en P03 hubo 9, 8 y 11 errores `500` sobre 138, 134 y 130 solicitudes en tres corridas, porque un `GET` falla si sus tres intentos caen en la instancia caída (cada uno espera el timeout de conexión de 2 s). Con el health-check, la misma prueba dio 0 errores de 383: la instancia caída dejó de elegirse a los ~1,2 s. Las escrituras (`POST`, `PUT`, `PATCH`) que el LoadBalancer dirija a la instancia caída fallan (se observó `500` alternado) y el cliente debe reintentarlas. Con una parada ordenada (`stop`) no hubo errores. Si no queda ninguna instancia registrada, el Gateway responde `503`.
- **Un `Retry` por ruta se suma al global:** el filtro `Retry` está en `default-filters`. Si se agrega otro `Retry` dentro de una ruta, no reemplaza al global, se acumula.
- **Timeouts:** conexión 2 s, respuesta 10 s.
- **Caché DNS de 5 s** (`ResolucionDnsConfig`, `gateway.dns.cache-ttl`): las instancias se anuncian por su nombre de Compose y el Gateway lo resuelve al conectar. Sin este ajuste, Reactor Netty guardaba la IP según el TTL del DNS de Docker; al detener e iniciar las dos instancias de productos, Docker puede intercambiar sus IP y el Gateway respondía `500` a todas las solicitudes de productos (también a los `GET`) aunque Eureka y el DNS ya estuvieran bien. Ahora el nombre se vuelve a resolver en segundos.
- **Log por solicitud** (`RequestLoggingFilter`): `GW method=GET path=/api/productos/ping route=servicio-productos target=host:8082 instanceId=productos-2 status=200 ms=12`. `target` es la instancia elegida por el LoadBalancer; si el servicio responde con el header `X-Instance-Id`, aparece en `instanceId`. Es la base de la evidencia de P02 y P03. En un reintento se registra la solicitud una sola vez, con el destino del último intento.
- **Actuator:** `/actuator/health` y, en solo lectura, `/actuator/gateway/routes`, `/actuator/gateway/globalfilters` y `/actuator/gateway/routefilters`. El endpoint `gateway` llega con acceso `NONE` por defecto en Spring Boot 3.4+; se habilita con `management.endpoint.gateway.access: read-only` (no `unrestricted`, que permitiría crear y borrar rutas sin autenticación).
- **Intentos fallidos:** el log registra solo la línea del último intento; los intentos fallidos de un reintento no aparecen en el log del Gateway.

**Verificación manual (procesos locales):** con dos instancias de `servicio-productos` (8081 y 8082), 10 solicitudes alternaron entre ambas. Al terminar de golpe la instancia 8081, las 10 solicitudes siguientes se atendieron por 8082 sin error de Gateway y, pasado el tiempo de expulsión, todas fueron a 8082.

## Base de datos: bases, roles y replicación

Un único clúster PostgreSQL 17: el primario (`primary`) y dos réplicas físicas (`replica1` y `replica2`) con streaming WAL asíncrono. Todo lo que se describe aquí lo crea [`database/primary-init.sh`](../database/primary-init.sh) al inicializar el primario y llega a las réplicas por WAL, sin pasos manuales.

### Bases y roles

| Base | Rol (dueño) | Usado por | Variable con la clave (`.env`) |
|---|---|---|---|
| `productos_db` | `productos_app` | `servicio-productos` | `PRODUCTOS_DB_PASSWORD` |
| `pedidos_db` | `pedidos_app` | `servicio-pedidos` | `PEDIDOS_DB_PASSWORD` |
| `pagos_db` | `pagos_app` | `servicio-pagos` (Go/gRPC) | `PAGOS_DB_PASSWORD` |
| `laboratorio` | `admin` (superusuario, `POSTGRES_USER`) | Administración y pruebas manuales | `POSTGRES_PASSWORD` |
| — | `replicator` (solo `REPLICATION`) | Réplicas (`pg_basebackup` y streaming) | `REPLICATION_PASSWORD` |

- Cada rol de servicio es **dueño de su base**: puede crear y modificar sus tablas (por ejemplo con JPA o Flyway) sin permisos extra.
- **Aislamiento:** se revocó a `PUBLIC` el permiso `CONNECT` sobre `productos_db`, `pedidos_db`, `pagos_db`, `postgres`, `laboratorio` y `template1` (`template0` no admite conexiones). Así cada rol solo puede conectarse a su base: `productos_app` a `productos_db`, `pedidos_app` a `pedidos_db` y `pagos_app` a `pagos_db`. Cualquier otro intento falla con `permission denied for database ... User does not have CONNECT privilege`, tanto en el primario como en las réplicas, porque los permisos también se replican.
- Los nombres de bases y roles son fijos. Solo las claves salen del `.env` (ver `.env.example`).

### Datos de conexión para los servicios

Los servicios de negocio están en la red `red_datos` y llegan a PostgreSQL por el nombre del servicio de Compose, siempre en el puerto interno `5432`:

| Nodo | Uso | URL JDBC (ejemplo con `productos_db`) |
|---|---|---|
| `primary` | Escrituras y lecturas críticas | `jdbc:postgresql://primary:5432/productos_db` |
| `replica1` | Lecturas ordinarias | `jdbc:postgresql://replica1:5432/productos_db` |
| `replica2` | Lecturas ordinarias | `jdbc:postgresql://replica2:5432/productos_db` |

Usuario: `productos_app` (o `pedidos_app` con `pedidos_db`). Clave: `${PRODUCTOS_DB_PASSWORD}` (o `${PEDIDOS_DB_PASSWORD}`). El módulo `persistence-routing` recibe estos datos con las propiedades `persistence.routing.*` (o sus variables de entorno `PERSISTENCE_ROUTING_*`), documentadas en su [README](../persistence-routing/README.md).

Desde el host se puede entrar a cada nodo por los puertos `5432`, `5433` y `5434` (ver [Puertos](#puertos)).

### Retención de WAL: slots de replicación

Cuando una réplica se detiene, el primario tiene que conservar el WAL que esa réplica no recibió. Si no lo hace, la réplica no puede ponerse al día al volver (P08). Se evaluaron dos opciones:

| | `wal_keep_size` (configuración anterior: 256 MB) | Slots de replicación (elegida) |
|---|---|---|
| Qué retiene | Un tamaño fijo de WAL, esté o no caída alguna réplica | Exactamente el WAL que cada réplica aún no confirmó |
| Réplica caída mucho tiempo | Si se generan más de 256 MB, el WAL se borra y la réplica **no puede recuperarse** (`requested WAL segment ... has already been removed`) | Se recupera sola mientras no se supere el tope |
| Riesgo | Pérdida de la réplica | **Acumulación de WAL** en el disco del primario mientras la réplica está caída |

**Decisión:** un slot físico por réplica (`replica1` y `replica2`), creado en `primary-init.sh` con `immediately_reserve = true` para que retenga WAL desde el primer momento. Cada réplica lo usa con `pg_basebackup -S`, y `-R` deja `primary_slot_name` en su configuración. El riesgo de acumulación se acota con **`max_slot_wal_keep_size = 1GB`**: si una réplica caída deja retenido más de 1 GB, PostgreSQL invalida su slot y libera el WAL, protegiendo el disco del primario a costa de esa réplica.

Estado de los slots (cuánto WAL retiene cada uno y si sigue siendo válido):

```bash
docker compose exec primary sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "SELECT slot_name, active, wal_status, safe_wal_size, restart_lsn FROM pg_replication_slots;"'
```

`wal_status` es `reserved` en condiciones normales, `extended` o `unreserved` si se acerca al tope, y `lost` si el slot se invalidó. Una réplica con el slot en `lost` no puede ponerse al día y hay que reconstruirla desde una copia nueva. Se reconstruye así (borra solo el volumen de esa réplica; el slot sigue existiendo en el primario):

```bash
docker compose rm -sf replica1
docker volume ls                        # buscar el volumen de replica1: <proyecto>_replica1_data
docker volume rm <proyecto>_replica1_data
echo "SELECT pg_drop_replication_slot('replica1'); SELECT pg_create_physical_replication_slot('replica1', true);" | docker compose exec -T primary sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB"'
docker compose up -d replica1
```

`<proyecto>` es el nombre del proyecto de Compose, que normalmente es el nombre de la carpeta del clon (`docker volume ls` muestra el nombre completo). Los mismos pasos, con su explicación, están en el [README](../README.md#una-réplica-postgresql).

Cada réplica se conecta con `application_name` igual a su slot, así que `pg_stat_replication` muestra `replica1` y `replica2` en lugar de `walreceiver`.

### Healthchecks

| Nodo | Se considera saludable cuando |
|---|---|
| `primary` | `pg_isready` responde por TCP (`-h 127.0.0.1`) |
| `replica1`, `replica2` | `pg_isready` responde **y** `pg_is_in_recovery()` devuelve `true`, es decir, sigue siendo standby y no fue promovida |

El healthcheck del primario consulta por TCP y no por el socket local: con un volumen vacío la imagen arranca primero un servidor temporal que solo escucha en el socket, y `pg_isready` por socket respondería antes de que los servicios puedan conectarse por red.

El healthcheck de las réplicas usa el socket local con el usuario `POSTGRES_USER`, que la imagen acepta sin clave dentro del contenedor. Por eso las réplicas reciben `POSTGRES_USER` y `POSTGRES_DB` en Compose; no inicializan nada con ellas.

### Inicialización y cambios

`primary-init.sh` solo se ejecuta cuando el volumen del primario está vacío. Si ya existía un laboratorio creado antes de este esquema, hay que recrearlo para obtener las bases, los roles y los slots:

```bash
docker compose down -v
docker compose up -d --build --wait
```

## Servicio de pagos (Go / gRPC) y cliente en pedidos

`servicio-pagos:9090` expone `pagos.v1.ValidacionPagos/ValidarMedioPago` ([contrato](../proto/pagos/v1/pagos.proto)) sobre HTTP/2 sin TLS. Se localiza por DNS de Compose, sin Eureka, y se conecta solo a `red_datos` y `red_mensajeria`.

### Cliente gRPC en `servicio-pedidos`

- **Código generado en el build:** `protobuf-maven-plugin` genera las clases Java desde `proto/` en `target/`, descargando `protoc` y `protoc-gen-grpc-java` para el sistema operativo. Funciona igual en el equipo y en el `Dockerfile`; no se versiona código generado.
- **Sin Eureka:** apunta a `servicio-pagos:9090` (`PAGOS_GRPC_DIRECCION`), sin TLS porque es tráfico interno.
- **Un canal compartido, perezoso:** no conecta hasta la primera solicitud, así que pedidos arranca sin `servicio-pagos`. No hay `depends_on`.
- **Deadline de 2 s por llamada** (`pagos.client.deadline`) y sin transacción de base de datos abierta mientras tanto.
- **Reconexión:** tras varios fallos, gRPC espera cada vez más antes de reconectar (hasta 2 minutos). El cliente reinicia esa espera cuando va a llamar y el canal está en fallo, para usar `servicio-pagos` en cuanto vuelve.
- **Respuestas:** `valido=false` es `422` y cualquier error gRPC es `503`; nunca se asume éxito ([detalle](api.md#validación-del-medio-de-pago-grpc)).

### Servidor Go (`servicio-pagos`)

El servicio aplica migraciones SQL embebidas en `pagos_db`, con historial, checksum y bloqueo transaccional. Crea `medio_pago` y cuatro ejemplos: válido, inactivo, sin saldo y con dos fallos transitorios de cobro configurados. La validación gRPC solo comprueba existencia, estado activo y límite; no consume saldo ni fallos. Cada consulta tiene timeout de 1 s y respeta el deadline del cliente. El healthcheck usa `grpc.health.v1.Health/Check` y comprueba PostgreSQL, sin depender de RabbitMQ. [Datos, rechazos reproducibles y pruebas](../servicio-pagos/README.md).

El consumidor de `pagos.comandos` procesa `pago.comando.procesar`. Registra el mensaje, actualiza saldo, guarda un único `cobro` por pedido y crea su respuesta en `outbox`, todo en una transacción. Rechazos de negocio no cambian el saldo. El despachador usa `SKIP LOCKED`, publisher confirms y publicación `mandatory`; conserva el `eventId` si debe reenviar. El consumidor confirma después del commit, reintenta fallos transitorios hasta tres veces por la cola `.retry` (TTL 5 s) y deriva descartes a `.dlq`. Los dos fallos del medio transitorio se persisten por pedido en `intento_cobro`, sin marcar el mensaje como procesado hasta completarlo. Consumidor y despachador se reconectan sin reiniciar el servidor gRPC.

## RabbitMQ

Compose levanta un nodo `rabbitmq` (imagen `rabbitmq:4.4-management`) para la mensajería del [diseño](diseno-eventos.md). Los tres servicios (`servicio-pedidos`, las dos instancias de `servicio-productos` y `servicio-pagos`) declaran la topología completa (exchanges `saga.exchange` y `saga.dlx`, y cada cola con su `.retry` y su `.dlq`), publican desde Outbox y consumen `pedidos.eventos`, `inventario.comandos` y `pagos.comandos` respectivamente.

- **Datos persistentes:** volumen `rabbitmq_data` y `hostname: rabbitmq`. El nombre del nodo (`rabbit@<hostname>`) forma parte de la ruta de datos; sin un hostname fijo, cada contenedor nuevo empezaría vacío.
- **Usuario:** `RABBITMQ_USER` y `RABBITMQ_PASSWORD` del `.env`, creado solo con el volumen vacío. El usuario `guest` por defecto no se usa.
- **Healthcheck:** `rabbitmq-diagnostics check_port_connectivity`, saludable cuando sus puertos aceptan conexiones.
- **Conexión de los servicios:** `rabbitmq:5672` en `red_mensajeria`, con variables `SPRING_RABBITMQ_*` para Java y `RABBITMQ_*` para Go.
- **Salud de los servicios Java:** `management.health.rabbit.enabled=false`. El Gateway consulta `/actuator/health`; con el indicador activo, al caer el broker dejaría de enviar solicitudes REST que no dependen de él. Por el mismo motivo no hay `depends_on` hacia `rabbitmq`. El estado del broker se consulta con `docker compose ps` o en la interfaz de administración.

## Puertos

| Servicio | Puerto en el host |
|---|---|
| Eureka | 8761 |
| Gateway | 8080 |
| servicio-productos (instancia 1) | 8081 |
| servicio-productos (instancia 2) | 8082 |
| servicio-pedidos | 8083 |
| servicio-pagos (gRPC) | 9090 (interno `servicio-pagos:9090`) |
| PostgreSQL primario | 5432 (interno `primary:5432`) |
| PostgreSQL réplica 1 | 5433 (interno `replica1:5432`) |
| PostgreSQL réplica 2 | 5434 (interno `replica2:5432`) |
| RabbitMQ (AMQP) | 5672 (interno `rabbitmq:5672`) |
| RabbitMQ (interfaz de administración) | 15672 |

## Redes de Compose

| Red | Quién está conectado | Para qué |
|---|---|---|
| `red_app` | `api-gateway`, `discovery-server`, `servicio-productos-1`, `servicio-productos-2`, `servicio-pedidos` | Tráfico HTTP: Gateway a servicios, servicios a Eureka y `servicio-pedidos` a `servicio-productos` |
| `red_datos` | `servicio-productos-1`, `servicio-productos-2`, `servicio-pedidos`, `servicio-pagos`, `primary`, `replica1`, `replica2` | Tráfico hacia PostgreSQL y replicación entre el primario y las réplicas |
| `red_mensajeria` | `servicio-productos-1`, `servicio-productos-2`, `servicio-pedidos`, `servicio-pagos`, `rabbitmq` | Tráfico AMQP y llamadas gRPC de pedidos a pagos |

Los tres contenedores Java de negocio están en las tres redes; pagos solo está en las redes
de datos y mensajería. El Gateway y Eureka solo están en `red_app`: no pueden llegar a la base
de datos ni al broker. Cada cliente Java de Eureka anuncia su nombre de servicio de Compose
(`EUREKA_INSTANCE_HOSTNAME`), no una IP. Pagos no se registra en Eureka.

## Diagrama

Los diagramas (componentes con puertos y redes, enrutamiento de persistencia y secuencia de la creación de un pedido) están en [diagrama-arquitectura.md](diagrama-arquitectura.md). El de componentes también está en el [README](../README.md#arquitectura).

## Flujo de una operación de negocio

Creación de un pedido (`POST /api/pedidos`), la operación que cruza todos los componentes. La secuencia dibujada está en [diagrama-arquitectura.md](diagrama-arquitectura.md#secuencia-crear-un-pedido).

1. **Cliente a Gateway.** `POST /api/pedidos` con `{"productoId": 1, "cantidad": 2, "medioPagoId": "mp-demo-1"}`. La ruta `/api/pedidos/**` coincide con `lb://servicio-pedidos`; el Gateway quita el prefijo `/api` y elige una instancia registrada en Eureka con su copia local del registro. Eureka no interviene en cada solicitud.
2. **Gateway a `servicio-pedidos`.** Llega `POST /pedidos`. El `POST` no se reintenta en el Gateway.
3. **`servicio-pedidos` a `servicio-productos`: precio.** `GET /productos/{id}` a `http://servicio-productos`, un nombre lógico que Spring Cloud LoadBalancer resuelve con el registro de Eureka y reparte entre las dos instancias. La instancia lee el producto en una réplica (lectura ordinaria, `readOnly`). Si no existe responde `404`; si no hay instancias o no responde, `servicio-pedidos` responde `503`.
4. **`servicio-pedidos` a `servicio-pagos`: medio de pago.** `ValidarMedioPago` por gRPC, con el total en centavos, el `correlationId` del pedido y un deadline de 2 s. Un rechazo responde `422`; un error o un timeout, `503`.
5. **Guardado.** En una sola transacción en el **primario** de `pedidos_db`: el pedido `PENDIENTE` con el total (`precio × cantidad`), su primera línea de historial y el comando `inventario.comando.reservar` en el outbox. Durante las llamadas HTTP y gRPC no hay ninguna transacción abierta.
6. **Respuesta.** `202` con el pedido y `Location`. El broker no interviene en la solicitud.
7. **Despacho.** Cada segundo, el despachador toma los pendientes (`FOR UPDATE SKIP LOCKED`), los publica en `saga.exchange` y los marca como enviados solo tras la confirmación del broker.
8. **Respuestas de los participantes.** `servicio-pedidos` consume `pedidos.eventos`. En una transacción registra el `eventId`, cambia el estado con una sentencia condicional, anota el historial y deja el siguiente comando en el outbox; después hace ACK.
9. **Consulta.** `GET /api/pedidos/{id}?consistencia=fuerte` se atiende desde el primario (lectura crítica, `@ReadFromPrimary`): una réplica con retraso podría no tener el pedido o su último estado. Sin el parámetro, es una lectura ordinaria y, como el listado, se reparte entre las réplicas.

Estados y transiciones en [api.md](api.md#servicio-pedidos). Qué pasa cuando algo falla:

- **Antes de guardar** (producto inexistente, `servicio-productos` caído, medio de pago no válido, `servicio-pagos` caído o lento): no se crea nada.
- **RabbitMQ caído:** el pedido se crea igual y el comando queda pendiente en el outbox hasta que el broker vuelve.
- **El proceso cae entre publicar y marcar como enviado:** el mensaje sale otra vez con el mismo `eventId` y el consumidor lo descarta.
- **Un participante caído:** su comando espera en la cola; el pedido queda en un estado intermedio (la Saga no tiene timeout).
- **Fallo al procesar un evento:** hasta 3 reintentos por la cola `.retry`; después, `pedidos.eventos.dlq`.
- **Una instancia de `servicio-productos` caída:** `servicio-pedidos` repite una vez en la otra instancia la consulta del producto.
- **Una réplica PostgreSQL caída:** las lecturas continúan por la otra réplica (o por el primario si no queda ninguna); el cliente no ve errores.

El `X-Request-Id` viaja del cliente a `servicio-pedidos` y de ahí a `servicio-productos`; el `correlationId` del pedido acompaña a todos sus mensajes y, con el `eventId`, aparece en los logs.
