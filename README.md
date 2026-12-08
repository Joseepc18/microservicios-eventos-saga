# Microservicios orientados a eventos con Saga

Proyecto de la asignatura **Aplicaciones Distribuidas** (Universidad Estatal Península de Santa Elena).

Reto para evolucionar un sistema de microservicios hacia una arquitectura orientada a eventos con RabbitMQ, Saga, Outbox y un servicio en Go con gRPC.

El punto de partida es un sistema de microservicios en Spring Boot con descubrimiento dinámico (Eureka), un único punto de entrada con balanceo de carga (Spring Cloud Gateway) y una capa PostgreSQL con un nodo primario y dos réplicas de lectura. Todo se levanta con Docker Compose.

> **Estado:** está implementada toda la arquitectura del reto: infraestructura (RabbitMQ, `pagos_db`, Spring AMQP), **`servicio-pedidos`** (validación gRPC del medio de pago, Saga orquestada, Transactional Outbox y consumo idempotente), **`servicio-productos`** (reserva y liberación de inventario por mensajería) y **`servicio-pagos`** en Go (validación gRPC y cobros por mensajería, Outbox e idempotencia). Un pedido nuevo valida el medio de pago por gRPC y recorre automáticamente toda la Saga. Están implementadas las diez pruebas P01–P10 con sus evidencias, y la documentación y la entrega final (#11 y #12) están completas. El sistema base se construyó en la [actividad anterior](actividad-anterior/README.md) y el diseño está en [docs/diseno-eventos.md](docs/diseno-eventos.md).

## Equipo

| Integrante | Contribución en este reto | Issues |
|---|---|---|
| Joseepc18 | Preparación del repositorio, diseño de la arquitectura de eventos, RabbitMQ y base de pagos, Saga orquestada con Outbox en `servicio-pedidos`, validación gRPC del medio de pago, pruebas P01 y P08 | #1, #2, #3, #4, #8 |
| DayronQV | `servicio-pagos` en Go (persistencia y validación gRPC), cobros por mensajería con Outbox e idempotencia, pruebas P05, P07, P09 y P10; documentación de pagos | #6, #7, #10, #11 (pagos) |
| LuisAnchundia | Reserva y liberación de inventario por mensajería en `servicio-productos`, pruebas P02, P03, P04 y P06 | #5, #9 |

La documentación (#11) y la entrega (#12) son de los tres. Video de la entrega: [enlace](https://drive.google.com/file/d/1XXLAioPeyZ9-QTZc2MGaS2HyqDDfqI9k/view?usp=sharing).

En la actividad anterior, que dejó el sistema base: Joseepc18 hizo el descubrimiento, el Gateway y la integración con Docker Compose; DayronQV, la persistencia replicada y el enrutamiento de lecturas y escrituras; LuisAnchundia, los microservicios de negocio y su comunicación.

## Descripción del sistema

El dominio es un catálogo de productos con pedidos:

- **`servicio-productos`** (dos instancias idénticas) administra el catálogo y reserva o libera inventario por mensajería como participante de la Saga.
- **`servicio-pedidos`** registra pedidos y orquesta la Saga. Para crear uno consulta el precio en `servicio-productos` por su nombre lógico de Eureka, sin URLs fijas, y valida el medio de pago contra `servicio-pagos` por gRPC (deadline de 2 s); la reserva, el cobro y la liberación viajan como mensajes y se publican con Transactional Outbox.
- **`api-gateway`** es el único punto de entrada (`/api/productos/**` y `/api/pedidos/**`). Reparte las solicitudes por turnos entre las instancias registradas en Eureka y reintenta los `GET` ante una instancia caída.
- **`discovery-server`** (Eureka) mantiene el registro de instancias. Sus tiempos están ajustados para que la caída de una instancia se note en segundos.
- **`servicio-pagos`** (Go) valida medios de pago por gRPC y procesa cobros por RabbitMQ, con protección contra duplicados, Outbox, reintentos y DLQ. La validación no descuenta saldo; el cobro sí lo comprueba y descuenta al aprobar. Usa `pagos_db` con `pagos_app`, se localiza por DNS de Compose (`servicio-pagos:9090`) y no se registra en Eureka. [Comandos y pruebas](servicio-pagos/README.md).
- **PostgreSQL** corre como un primario y dos réplicas físicas con replicación por WAL. Cada servicio tiene su propia base (`productos_db`, `pedidos_db`, `pagos_db`) y su propio rol, sin acceso a las bases de los demás. Pagos consulta el primario.
- **`persistence-routing`** es una librería compartida: envía las escrituras al primario y reparte las lecturas entre las réplicas sanas. Si una réplica cae, sale de la rotación; si ninguna responde, las lecturas pasan al primario. Las lecturas que deben ver una escritura reciente se declaran críticas y van siempre al primario.
- **RabbitMQ** (con interfaz de administración) lleva los mensajes de la Saga. Los tres servicios (`servicio-pedidos`, las dos instancias de `servicio-productos` y `servicio-pagos`) declaran la topología completa, publican por outbox y consumen sus colas.

Eureka administra solo a los microservicios. La elección de réplicas PostgreSQL es otra responsabilidad y la resuelve `persistence-routing`.

## Arquitectura

```mermaid
flowchart LR
    cliente["Cliente HTTP<br/>curl, navegador o requests/"]

    subgraph red_app["red_app"]
        gw["api-gateway<br/>Spring Cloud Gateway<br/>host 8080"]
        eureka["discovery-server<br/>Eureka<br/>host 8761"]
    end

    subgraph negocio["Servicios de negocio<br/>(red_app, red_datos y red_mensajeria)"]
        prod1["servicio-productos<br/>instancia 1: productos-1<br/>host 8081"]
        prod2["servicio-productos<br/>instancia 2: productos-2<br/>host 8082"]
        ped["servicio-pedidos<br/>pedidos-1<br/>host 8083"]
    end

    subgraph red_datos["red_datos: PostgreSQL 17"]
        primary[("primary<br/>escrituras<br/>host 5432")]
        replica1[("replica1<br/>solo lectura<br/>host 5433")]
        replica2[("replica2<br/>solo lectura<br/>host 5434")]
    end

    subgraph red_mensajeria["red_mensajeria"]
        rabbit["rabbitmq<br/>AMQP host 5672<br/>administración host 15672"]
    end

    pagos["servicio-pagos (Go)<br/>gRPC host 9090<br/>red_datos y red_mensajeria"]
    pagos -->|"pagos_db, primario"| primary
    pagos <-->|"comandos de cobro y resultados"| rabbit

    cliente -->|"HTTP /api/**"| gw
    gw -->|"lb://servicio-productos"| prod1
    gw -->|"lb://servicio-productos"| prod2
    gw -->|"lb://servicio-pedidos"| ped
    ped -->|"por nombre lógico"| prod1
    ped -->|"por nombre lógico"| prod2
    ped -->|"ValidarMedioPago (gRPC)"| pagos
    ped <-->|"mensajes de la Saga"| rabbit
    prod1 <-->|"inventario.comandos / eventos"| rabbit
    prod2 <-->|"inventario.comandos / eventos"| rabbit

    gw -.->|"registro y consulta"| eureka
    negocio -.->|"registro, latido y consulta"| eureka

    negocio ==>|"escrituras y lecturas críticas"| primary
    negocio -->|"lecturas ordinarias, por turnos"| replica1
    negocio -->|"lecturas ordinarias, por turnos"| replica2
    primary -->|"replicación WAL asíncrona"| replica1
    primary -->|"replicación WAL asíncrona"| replica2
```

- **Líneas punteadas:** descubrimiento en Eureka. **Líneas gruesas:** escrituras y lecturas críticas, al primario. **Líneas finas hacia las réplicas:** lecturas ordinarias.
- El Gateway y Eureka solo están en `red_app`; PostgreSQL solo en `red_datos`; RabbitMQ solo en `red_mensajeria`; los servicios Java de negocio están en las tres redes. Pagos está en `red_datos` y `red_mensajeria`. El Gateway no puede llegar a la base de datos ni al broker.
- Los números "host" son los puertos publicados en la máquina del usuario.

Otros diagramas (enrutamiento de persistencia y secuencia de la creación de un pedido) en [docs/diagrama-arquitectura.md](docs/diagrama-arquitectura.md). Decisiones de diseño, tiempos de detección de Eureka, rutas del Gateway y esquema de la base de datos en [docs/arquitectura.md](docs/arquitectura.md).

### Responsabilidades, protocolos y datos

| Componente | Responsabilidad | Protocolos | Datos que le pertenecen |
|---|---|---|---|
| `api-gateway` | Único punto de entrada HTTP | HTTP hacia los servicios, por nombre lógico de Eureka | Ninguno |
| `servicio-pedidos` | Registra pedidos y orquesta la Saga | REST hacia productos (precio), gRPC hacia pagos (validación), RabbitMQ (reserva, cobro y liberación) | `pedidos_db`: pedidos, historial de transiciones, Outbox y mensajes procesados |
| `servicio-productos` | Catálogo, reserva y liberación de inventario | REST (catálogo), RabbitMQ (comandos y eventos de inventario) | `productos_db`: productos, reservas, Outbox y mensajes procesados |
| `servicio-pagos` | Valida medios de pago y procesa cobros simulados | gRPC en el puerto 9090, RabbitMQ | `pagos_db`: medios de pago, cobros, intentos transitorios, Outbox y mensajes procesados |
| `rabbitmq` | Transporta los comandos y eventos de la Saga | AMQP: `saga.exchange` y las colas `inventario.comandos`, `pagos.comandos` y `pedidos.eventos`, cada una con su `.retry` y su `.dlq` | Mensajes en tránsito (colas durables) |

Ningún servicio consulta las tablas de otro: cada uno solo accede a su propia base.

### Puertos

| Componente | Puerto en el host | Cambiar en `.env` |
|---|---|---|
| Eureka (dashboard) | 8761 | `EUREKA_PORT` |
| Gateway | 8080 | `GATEWAY_PORT` |
| servicio-productos, instancia 1 | 8081 | `PRODUCTOS_1_PORT` |
| servicio-productos, instancia 2 | 8082 | `PRODUCTOS_2_PORT` |
| servicio-pedidos | 8083 | `PEDIDOS_PORT` |
| servicio-pagos (gRPC) | 9090 | `PAGOS_GRPC_PORT` |
| PostgreSQL primario | 5432 | no (fijo en `docker-compose.yml`) |
| PostgreSQL réplica 1 | 5433 | no (fijo en `docker-compose.yml`) |
| PostgreSQL réplica 2 | 5434 | no (fijo en `docker-compose.yml`) |
| RabbitMQ (AMQP) | 5672 | `RABBITMQ_PORT` |
| RabbitMQ (interfaz de administración) | 15672 | `RABBITMQ_UI_PORT` |

Dentro de la red de Compose cada contenedor usa su puerto interno (el mismo número en las aplicaciones, `5432` en los tres nodos de PostgreSQL y `5672`/`15672` en RabbitMQ), así que cambiar un puerto del host no afecta la comunicación entre servicios.

## REST, gRPC y mensajería: diferencias observadas

El sistema usa los tres a propósito (el motivo está en [docs/diseno-eventos.md](docs/diseno-eventos.md#2-comunicación)). Lo que sigue sale de las pruebas con el sistema real; los tiempos son de una ejecución en una sola máquina, no promedios.

| | REST (precio del producto) | gRPC (validar el medio de pago) | RabbitMQ (reserva, cobro y liberación) |
|---|---|---|---|
| Quién espera | `servicio-pedidos` espera la respuesta | Espera, con un plazo de 2 s | Nadie: el `202` se responde antes de que la Saga avance |
| Contrato | JSON descrito en [docs/api.md](docs/api.md); el compilador no lo comprueba | [`pagos.proto`](proto/pagos/v1/pagos.proto) genera el cliente Java y el servidor Go; los motivos de rechazo son un enum | Sobre JSON con `eventId`, `tipo`, `fecha`, `correlationId` y `datos`, validado al consumir; un mensaje mal formado va a la DLQ (P06) |
| Si el otro servicio cae | Mientras quede una instancia de productos, el Gateway y el balanceador reintentan los `GET` en otra; sin ninguna, `503` | P10: con Go detenido, `503` y no se crea nada. La primera solicitud tardó 2,42 s (el plazo) y la siguiente 0,06 s (sin conexión). Al volver Go, la primera respondió `202` en 0,30 s sin reiniciar pedidos | P08: con el broker detenido, `202` en 0,06 s; el comando queda en el Outbox y el pedido llega a `CONFIRMADO` 13 s después de que vuelve. P02 y P03: con el consumidor apagado el mensaje espera en la cola y se procesa en menos de 2 s al volver |
| Entrega y repeticiones | La solicitud llega una vez o falla a la vista del cliente | Igual; la validación no cobra ni reserva, así que repetirla no tiene efectos | Al menos una vez: puede llegar repetido. P04: reenviar tres mensajes con el mismo `eventId` no cambió ni el stock ni el saldo. P05: dos fallos se recuperan solos; con un fallo persistente, tres reintentos y la DLQ |
| Cuándo se conoce el resultado | En la misma respuesta | En la misma respuesta: decide entre `202` y `422` antes de guardar nada (P09: `422` en 0,04 s, con el motivo) | Después. Hay que consultar `GET /api/pedidos/{id}` (estado, motivo e historial); si el cobro se rechaza, la compensación devuelve el stock (P07) |

Lo que se paga con cada uno:

- **REST y gRPC** dan una respuesta inmediata, pero acoplan en el tiempo: si el otro servicio no contesta, no hay pedido. Por eso se usan solo para lo que hace falta antes de empezar (el precio y la validación del medio de pago).
- **RabbitMQ con Outbox** permite aceptar el pedido aunque un participante o el broker estén caídos, y el trabajo se completa al volver. A cambio hay consistencia eventual: el `202` no dice si el pedido se confirmará (en P06 llegó a `CONFIRMADO` unos 3 s después), la entrega puede repetirse y los consumidores deben ser idempotentes.
- **Limitación:** la Saga no tiene tiempo máximo. Si un participante no vuelve, el pedido queda en un estado intermedio (en P05, con el cobro en la DLQ, el pedido se queda en `INVENTARIO_RESERVADO`).

## Estructura del repositorio

```
.
├── actividad-anterior/  Plan, informe, evidencias y scripts P01-P08 de la actividad anterior
├── database/            Scripts de inicialización del primario y de las réplicas
├── docs/                Arquitectura, diagramas, API, evidencias (evidencias/) y material de referencia
├── requests/            Colección de solicitudes HTTP (.http)
├── scripts/             Scripts de pruebas experimentales y funciones comunes (lib/)
├── persistence-routing/ Librería compartida de enrutamiento de lecturas y escrituras
├── proto/               Contrato gRPC con servicio-pagos (genera el cliente Java y el servidor Go)
├── discovery-server/    Eureka Server
├── api-gateway/         Spring Cloud Gateway
├── servicio-productos/  Microservicio de catálogo e inventario
├── servicio-pedidos/    Microservicio de pedidos
├── servicio-pagos/      Servicio Go, migraciones, validación gRPC y pruebas
├── .env.example         Plantilla de configuración (se copia a .env)
├── pom.xml              POM padre (Maven multi-módulo); mvnw y mvnw.cmd: Maven Wrapper
└── docker-compose.yml   Despliegue completo
```

## Requisitos

| Requisito | Para qué | Notas |
|---|---|---|
| Git | Clonar el repositorio | |
| Docker con Compose v2 (`docker compose`) | Construir y ejecutar todo el sistema | En Windows y macOS, Docker Desktop. Se necesita una versión reciente de Compose (`up --wait`; el entorno aislado usa `!reset` y `!override`); se desarrolló con Docker 29 y Compose 5 |
| Conexión a Internet | La primera vez | Descarga las imágenes base, Maven y las dependencias. La primera construcción completa tarda unos 4 minutos (medido en Docker Desktop) |
| Puertos libres: 8080-8083, 8761, 9090, 5432-5434, 5672, 15672 | Publicar los servicios en el host | Los de las aplicaciones y RabbitMQ se cambian en `.env`; los de PostgreSQL no |
| Bash, `curl` y `awk` | Solo para los scripts de pruebas y los ejemplos con `curl` | En Windows, Git Bash (viene con Git for Windows) |
| Java 21 | Solo para compilar o probar **fuera de Docker** | No hace falta instalar Maven: el repositorio incluye Maven Wrapper (`mvnw`) |
| Go 1.27 | Solo para compilar o probar pagos **fuera de Docker** | Dentro de Docker se incluyen Go y los generadores protobuf |

Para levantar el sistema no hace falta Java ni Maven en el equipo: las imágenes se compilan dentro de Docker.

## Dependencias

| Tecnología | Versión |
|---|---|
| Java | 21 |
| Spring Boot | 3.5.16 |
| Spring Cloud | 2025.0.3 (Eureka Server y Client, Gateway, LoadBalancer) |
| Maven (por el Wrapper) | 3.9.16 |
| PostgreSQL | 17 (imagen `postgres:17`) |
| RabbitMQ | 4.4 (imagen `rabbitmq:4.4-management`) |
| Spring AMQP | Gestionada por Spring Boot (`spring-boot-starter-amqp`) |
| gRPC (Java) | 1.86.0, con Protocol Buffers 3.25.9 |
| Flyway | Gestionada por Spring Boot (crea el esquema y carga los datos de ejemplo) |
| Go / gRPC-Go / protobuf-Go / pgx | 1.27 / 1.85.0 / 1.36.12 / 5.11.0 |
| Cliente AMQP de Go | `rabbitmq/amqp091-go` 1.17.0 |
| Imágenes de las aplicaciones | `eclipse-temurin:21-jdk` (compilación) y `eclipse-temurin:21-jre` (ejecución) |

Las versiones están definidas en el [`pom.xml`](pom.xml), [`servicio-pagos/go.mod`](servicio-pagos/go.mod) y en los `Dockerfile` de cada módulo.

## Instalación

```bash
git clone https://github.com/Joseepc18/microservicios-eventos-saga.git
cd microservicios-eventos-saga
cp .env.example .env
```

En PowerShell o CMD, el último comando es `copy .env.example .env`. El archivo `.env` no se versiona.

## Configuración

Todo se configura en el archivo `.env`, que se crea a partir de [`.env.example`](.env.example). Hay que reemplazar las claves de ejemplo; el resto de valores sirven tal cual.

> Todas las claves son obligatorias: sin ellas `docker compose` se detiene con un mensaje como `Defina POSTGRES_PASSWORD en el archivo .env`. Use solo letras y números para evitar problemas de interpolación de Compose con caracteres como `$` o `#`. Quien ya tenga un `.env` debe agregarle las variables nuevas de `.env.example` y, si su entorno es anterior a `pagos_db`, [recrearlo desde cero](#reiniciar-desde-cero): sin eso todo arranca, pero la base no existe.

### PostgreSQL

| Variable | Valor del ejemplo | Qué es |
|---|---|---|
| `POSTGRES_USER` | `admin` | Superusuario de PostgreSQL. Sirve para administrar y para las pruebas manuales; los servicios no lo usan |
| `POSTGRES_PASSWORD` | `cambiar_esta_clave` | Clave de ese superusuario. **Reemplazar** |
| `POSTGRES_DB` | `laboratorio` | Base administrativa inicial |
| `REPLICATION_PASSWORD` | `cambiar_esta_clave_de_replicacion` | Clave del rol `replicator`, con el que las réplicas copian y siguen al primario. **Reemplazar** |

### Credenciales de los servicios

Las bases y los roles tienen nombre fijo y los crea [`database/primary-init.sh`](database/primary-init.sh): `productos_db` con el rol `productos_app`, `pedidos_db` con el rol `pedidos_app` y `pagos_db` con el rol `pagos_app`. En `.env` solo se define la clave de cada rol.

| Variable | Valor del ejemplo | Qué es |
|---|---|---|
| `PRODUCTOS_DB_PASSWORD` | `cambiar_clave_productos` | Clave de `productos_app` (la usan las dos instancias de `servicio-productos`). **Reemplazar** |
| `PEDIDOS_DB_PASSWORD` | `cambiar_clave_pedidos` | Clave de `pedidos_app` (la usa `servicio-pedidos`). **Reemplazar** |
| `PAGOS_DB_PASSWORD` | `cambiar_clave_pagos` | Clave de `pagos_app`, usada por `servicio-pagos`. **Reemplazar** |

> Las claves se aplican solo cuando se crea el volumen del primario. Si se cambian en `.env` después del primer arranque, los roles existentes conservan la clave anterior: hay que recrear el entorno con `docker compose down -v` (borra los datos).

### RabbitMQ

| Variable | Valor del ejemplo | Qué es |
|---|---|---|
| `RABBITMQ_USER` | `saga` | Usuario único del broker: lo usan los servicios y la interfaz de administración |
| `RABBITMQ_PASSWORD` | `cambiar_clave_rabbitmq` | Clave de ese usuario. **Reemplazar** |
| `SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP` *(opcional)* | `true` | Activa o pausa el consumidor de `inventario.comandos` en ambas instancias de `servicio-productos` sin detener su API REST (se usa en P02 y P03; por defecto `true`) |

La interfaz de administración está en http://127.0.0.1:15672 y se entra con esas credenciales. Los servicios Java las reciben como `SPRING_RABBITMQ_HOST`, `SPRING_RABBITMQ_USERNAME` y `SPRING_RABBITMQ_PASSWORD` (ver `docker-compose.yml`). Igual que en PostgreSQL, el usuario se crea solo con el volumen vacío.

### Validación del medio de pago (gRPC)

| Variable | Valor del ejemplo | Qué es |
|---|---|---|
| `PAGOS_GRPC_DIRECCION` | `servicio-pagos:9090` | Host y puerto gRPC donde `servicio-pedidos` valida el medio de pago. Es una dirección interna de la red de Compose, no un puerto publicado en el host |

Si la variable no está en `.env`, se usa ese mismo valor. El deadline (2 s, `pagos.client.deadline`) está en el `application.yml` de `servicio-pedidos`.

El contrato es [`pagos.v1.ValidacionPagos/ValidarMedioPago`](proto/pagos/v1/pagos.proto).
Recibe el medio de pago, el total en **centavos enteros** (`1250` equivale a `12.50`) y
el `correlationId`; devuelve `valido` y `motivo`. Una respuesta `valido=false` es una llamada
gRPC correcta con rechazo de negocio: Java la convierte en `422`. Un error de transporte
o un deadline agotado se convierte en `503`, sin crear pedido ni Outbox.

El cliente incluido en el contenedor permite [probar todos los motivos sin instalar herramientas](servicio-pagos/README.md#invocar-grpc-y-reproducir-los-rechazos).
`PAGOS_GRPC_PORT` cambia el acceso desde el host; no cambia `servicio-pagos:9090` entre contenedores.
No existe una API REST de pagos ni una ruta `/api/pagos` en el Gateway.

### Puertos publicados en el host

| Variable | Valor del ejemplo | Qué es |
|---|---|---|
| `EUREKA_PORT` | `8761` | Puerto del dashboard de Eureka |
| `GATEWAY_PORT` | `8080` | Puerto del Gateway, el punto de entrada |
| `PRODUCTOS_1_PORT` | `8081` | Acceso directo a la instancia 1 de `servicio-productos` |
| `PRODUCTOS_2_PORT` | `8082` | Acceso directo a la instancia 2 de `servicio-productos` |
| `PEDIDOS_PORT` | `8083` | Acceso directo a `servicio-pedidos` |
| `PAGOS_GRPC_PORT` | `9090` | Acceso gRPC a `servicio-pagos` |
| `RABBITMQ_PORT` | `5672` | Puerto AMQP de RabbitMQ |
| `RABBITMQ_UI_PORT` | `15672` | Interfaz de administración de RabbitMQ |

Si un puerto del host está ocupado (`ports are not available`), cambie el valor correspondiente (por ejemplo `GATEWAY_PORT=18080`). El puerto interno del contenedor no cambia.

### Identificadores de instancia

| Variable | Valor del ejemplo | Qué es |
|---|---|---|
| `GATEWAY_INSTANCE_ID` | `gateway-1` | Identificador del Gateway en Eureka |
| `PRODUCTOS_1_INSTANCE_ID` | `productos-1` | Identificador de la instancia 1 de productos. Es el valor del header `X-Instance-Id` de sus respuestas |
| `PRODUCTOS_2_INSTANCE_ID` | `productos-2` | Ídem, instancia 2 |
| `PEDIDOS_INSTANCE_ID` | `pedidos-1` | Identificador de `servicio-pedidos` |

El resto de la configuración (rutas del Gateway, tiempos de Eureka, reintentos, `persistence.routing.*`) está en los `application.yml` de cada módulo y en `docker-compose.yml`, y se explica en [docs/arquitectura.md](docs/arquitectura.md) y en el [README de persistence-routing](persistence-routing/README.md).

## Ejecución

> **Windows con Docker Desktop:** en todos los ejemplos se usa `127.0.0.1` y no `localhost`. En algunos equipos `localhost` resuelve primero a IPv6 (`::1`) y la solicitud se queda colgada.

### Iniciar

Desde la raíz del repositorio, con el `.env` ya creado:

```bash
docker compose up -d --build --wait
```

`--wait` devuelve el control cuando todos los contenedores están saludables. La primera construcción descarga las herramientas y dependencias de Java y Go. Eureka y el primario arrancan primero. El Gateway espera a Eureka; los servicios Java de negocio esperan a Eureka y al primario, no a las réplicas ni a RabbitMQ. Las réplicas esperan al primario y se inicializan con una copia base. Pagos solo espera al primario y aplica sus migraciones antes de servir gRPC. Son 10 contenedores: `discovery-server`, `api-gateway`, `servicio-productos-1`, `servicio-productos-2`, `servicio-pedidos`, `servicio-pagos`, `rabbitmq`, `primary`, `replica1` y `replica2`.

### Verificar

```bash
docker compose ps                                    # los 10 deben figurar como (healthy)
curl http://127.0.0.1:8080/actuator/health           # salud del Gateway: {"status":"UP",...}
curl http://127.0.0.1:8080/actuator/gateway/routes   # rutas lb:// cargadas
curl -H "Accept: application/json" http://127.0.0.1:8761/eureka/apps   # registro de Eureka en JSON
docker compose exec -T servicio-pagos /app/servidor healthcheck
docker compose exec -T servicio-pagos /app/servidor validar --medio mp-demo-1 --monto 1250
docker compose exec -T rabbitmq rabbitmqctl list_queues name messages_ready messages_unacknowledged consumers
```

En el dashboard de Eureka (http://127.0.0.1:8761) deben aparecer `API-GATEWAY`, `SERVICIO-PEDIDOS` y dos instancias de `SERVICIO-PRODUCTOS`, con instanceId `servicio-productos:productos-1` y `servicio-productos:productos-2`.

En RabbitMQ (comprobado con `rabbitmqctl list_queues` o en la pestaña *Queues and Streams* de http://127.0.0.1:15672), un entorno sano muestra las nueve colas de la Saga con `inventario.comandos` en `2` consumidores (las dos instancias de `servicio-productos`), `pedidos.eventos` en `1`, `pagos.comandos` en `1`, y las colas `.retry` y `.dlq` en `0` mensajes.

### Primeras solicitudes

Todo el tráfico normal pasa por el Gateway (puerto 8080). La primera solicitud puede tardar unos 9 s (arranque en frío); las siguientes responden en milisegundos:

```bash
# Catálogo de ejemplo. El header X-Instance-Id indica qué instancia respondió
curl -i http://127.0.0.1:8080/api/productos

# Crear un pedido de 2 unidades del producto 1: valida el medio de pago por gRPC (422 si no sirve,
# 503 si pagos no responde) y responde 202 con el pedido PENDIENTE; la Saga avanza hasta CONFIRMADO.
curl -i -X POST http://127.0.0.1:8080/api/pedidos \
  -H "Content-Type: application/json" \
  -d '{"productoId":1,"cantidad":2,"medioPagoId":"mp-demo-1"}'

# Consultar (estado, motivo e historial) y listar pedidos
curl "http://127.0.0.1:8080/api/pedidos/1?consistencia=fuerte"
curl http://127.0.0.1:8080/api/pedidos
```

En PowerShell, use `curl.exe` en lugar de `curl` (el alias `curl` es otro comando). Todas las operaciones, validaciones y códigos de error están en [docs/api.md](docs/api.md).

Para ver el comportamiento del sistema en los logs:

```bash
docker compose logs -f api-gateway                              # GW method=GET ... target=servicio-productos-1:8081 instanceId=productos-1 ...
docker compose logs servicio-pedidos | grep "DB route"         # nodo PostgreSQL usado en cada operación
```

En PowerShell, reemplace `| grep "DB route"` por `| Select-String "DB route"`.

### Detener

```bash
docker compose down        # detiene y elimina los contenedores; conserva los datos de PostgreSQL y RabbitMQ
docker compose down -v     # además elimina los volúmenes: reinicio desde cero, borra todos los datos
```

## Datos de prueba

No hay que cargar nada a mano.

**Productos.** Al arrancar, Flyway crea la tabla `producto` y carga estos cinco productos ([`V2__datos_de_ejemplo.sql`](servicio-productos/src/main/resources/db/migration/V2__datos_de_ejemplo.sql)). [`V3__reserva_y_mensajeria.sql`](servicio-productos/src/main/resources/db/migration/V3__reserva_y_mensajeria.sql) agrega las tablas `reserva_inventario` (una reserva por pedido con estado `RESERVADA` o `LIBERADA`), `outbox` y `mensaje_procesado`. En un entorno recién creado los productos reciben los ids 1 a 5:

| id | nombre | precio | stock |
|---|---|---|---|
| 1 | Laptop 14 pulgadas | 749.90 | 25 |
| 2 | Mouse inalámbrico | 12.50 | 150 |
| 3 | Teclado mecánico | 45.00 | 80 |
| 4 | Monitor 24 pulgadas | 139.99 | 40 |
| 5 | Auriculares | 29.75 | 100 |

**Pedidos.** La tabla `pedido` (la crea [`V1__crear_tabla_pedido.sql`](servicio-pedidos/src/main/resources/db/migration/V1__crear_tabla_pedido.sql)) empieza vacía; los pedidos se crean con `POST /api/pedidos`, que valida el medio de pago contra `servicio-pagos`. [`V2__saga_orquestada.sql`](servicio-pedidos/src/main/resources/db/migration/V2__saga_orquestada.sql) agrega los datos de la Saga, el historial, el outbox y el registro de mensajes procesados; se aplica sola sobre una base existente.

**Pagos.** El binario Go aplica sus [migraciones](servicio-pagos/internal/persistencia/migraciones/)
al arrancar y carga estos medios una sola vez. Todos tienen límite de `1000000` centavos
(`10000.00`) por operación:

| Medio | Validación gRPC dentro del límite | Resultado del cobro por RabbitMQ |
|---|---|---|
| `mp-demo-1` | Válido | Aprueba si conserva saldo suficiente; saldo inicial `5000000` centavos |
| `mp-inactivo` | Rechazado | No se inicia la Saga por el Gateway |
| `mp-sin-saldo` | Válido | Rechaza por saldo insuficiente; la Saga libera inventario y termina `RECHAZADO` |
| `mp-fallo-transitorio` | Válido | Falla los dos primeros intentos de cada pedido y permite el tercero si hay saldo |

Validar no comprueba ni reserva saldo y tampoco consume los fallos simulados. `202 PENDIENTE`
significa que empezó la Saga: consultar el pedido hasta `CONFIRMADO` o `RECHAZADO`.
Reiniciar pagos no repone saldos ni borra los intentos. La colección
[`requests/pagos.http`](requests/pagos.http) crea su propio producto y permite comprobar
aprobación, rechazos previos, compensación y reintentos sin asumir un producto existente.

**Bases de datos.** Para consultar a mano (dentro del contenedor, `psql` no pide clave):

```bash
docker compose exec primary sh -c 'psql -U "$POSTGRES_USER" -d productos_db -c "SELECT * FROM producto;"'
docker compose exec primary sh -c 'psql -U "$POSTGRES_USER" -d productos_db -c "SELECT id, pedido_id, producto_id, cantidad, estado FROM reserva_inventario ORDER BY id;"'
```

Los scripts de la [actividad anterior](actividad-anterior/README.md) crean además productos y pedidos de prueba en cada ejecución.

## Pruebas y compilación

### Compilar y ejecutar las pruebas Java

Solo hace falta Java 21. Las pruebas no usan Docker ni PostgreSQL. Desde la raíz del repositorio:

```bash
./mvnw -B clean verify
```

En PowerShell o CMD: `.\mvnw.cmd -B clean verify`. Compila los cinco módulos y ejecuta sus pruebas. La primera vez descarga Maven automáticamente.

En `servicio-pedidos`, Maven genera el cliente gRPC a partir de [`proto/`](proto/pagos/v1/pagos.proto) y descarga `protoc` según el sistema operativo: no hay que instalarlo. El código generado queda en `target/generated-sources/protobuf` y no se versiona; si el editor no encuentra el paquete `ec.edu.upse.distribuidas.pagos.v1`, compile una vez con Maven y recargue el proyecto.

Compilar o ejecutar un solo módulo, o construir su imagen (el contexto de build es la raíz):

```bash
./mvnw -pl discovery-server -am package
java -jar discovery-server/target/discovery-server-*.jar
docker build -f discovery-server/Dockerfile -t discovery-server .
```

### Pruebas de pagos en Go

Maven no ejecuta las pruebas de `servicio-pagos`. Con Go 1.27, desde `servicio-pagos/`,
se usan `go test ./...` y `go vet ./...`. Las pruebas que necesitan PostgreSQL o RabbitMQ
se omiten si no están habilitadas sus variables de integración: una ejecución unitaria
correcta no demuestra por sí sola el cobro con esas dependencias.
La [guía del servicio](servicio-pagos/README.md#pruebas) incluye el comando Docker que
ejecuta la suite con ambas dependencias reales y el detector de carreras, sin instalar Go
en el host. Para verificar Java → Go y la Saga completa, usar P05, P07, P09 y P10.

### Pruebas experimentales P01-P10

Con el entorno levantado (`docker compose up -d --build --wait`), desde Bash (en Windows, Git Bash):

| Prueba | Script | Evidencia | Estado |
|---|---|---|---|
| P01 · Flujo exitoso | [`scripts/p01-flujo-exitoso.sh`](scripts/p01-flujo-exitoso.sh) | [`docs/evidencias/P01/`](docs/evidencias/P01/README.md) | Implementada |
| P02 · Consumidor apagado | [`scripts/p02-consumidor-apagado.sh`](scripts/p02-consumidor-apagado.sh) | [`docs/evidencias/P02/`](docs/evidencias/P02/README.md) | Implementada |
| P03 · Recuperación del consumidor | [`scripts/p03-recuperacion-consumidor.sh`](scripts/p03-recuperacion-consumidor.sh) | [`docs/evidencias/P03/`](docs/evidencias/P03/README.md) | Implementada |
| P04 · Duplicado (`eventId`) | [`scripts/p04-duplicado-event-id.sh`](scripts/p04-duplicado-event-id.sh) | [`docs/evidencias/P04/`](docs/evidencias/P04/README.md) | Implementada |
| P05 · Reintentos y recuperación | [`scripts/p05-reintentos.sh`](scripts/p05-reintentos.sh) | [`docs/evidencias/P05/`](docs/evidencias/P05/README.md) | Implementada |
| P06 · Mensaje no procesable (DLQ) | [`scripts/p06-mensaje-dlq.sh`](scripts/p06-mensaje-dlq.sh) | [`docs/evidencias/P06/`](docs/evidencias/P06/README.md) | Implementada |
| P07 · Compensación | [`scripts/p07-compensacion.sh`](scripts/p07-compensacion.sh) | [`docs/evidencias/P07/`](docs/evidencias/P07/README.md) | Implementada |
| P08 · Caída del broker (Outbox) | [`scripts/p08-broker-caido.sh`](scripts/p08-broker-caido.sh) | [`docs/evidencias/P08/`](docs/evidencias/P08/README.md) | Implementada |
| P09 · gRPC real Java → Go | [`scripts/p09-grpc.sh`](scripts/p09-grpc.sh) | [`docs/evidencias/P09/`](docs/evidencias/P09/README.md) | Implementada |
| P10 · Servicio Go caído | [`scripts/p10-go-caido.sh`](scripts/p10-go-caido.sh) | [`docs/evidencias/P10/`](docs/evidencias/P10/README.md) | Implementada |

```bash
./scripts/p01-flujo-exitoso.sh
./scripts/p02-consumidor-apagado.sh
./scripts/p03-recuperacion-consumidor.sh
./scripts/p04-duplicado-event-id.sh
./scripts/p05-reintentos.sh
./scripts/p06-mensaje-dlq.sh
./scripts/p07-compensacion.sh
./scripts/p08-broker-caido.sh
./scripts/p09-grpc.sh
./scripts/p10-go-caido.sh
```

Cada script guarda su salida real (`salida.txt`) y los logs correlacionados (`logs-saga.txt`) en `docs/evidencias/<prueba>/`, y devuelve código distinto de cero si alguna verificación falla.

P05, P07, P09 y P10 crean sus propios productos y medios de pago, descubren el puerto publicado
del Gateway y pueden ejecutarse por separado y repetirse sin asumir identificadores ni saldos
iniciales de ejecuciones anteriores. P05 demuestra dos fallos y recuperación automática; también
provoca un fallo persistente, comprueba el límite de tres reintentos y la DLQ y, tras corregir
su propio medio de prueba, reenvía el mismo comando desde Outbox. Conserva la copia agotada en
DLQ como evidencia. P10 detiene únicamente Go y lo restaura también ante una salida anticipada.

Las pruebas se ejecutan en serie, sin otras solicitudes al mismo proyecto. `ENV_FILE` permite
seleccionar las credenciales y `GATEWAY` una URL explícita; `EVIDENCIAS_DIR` cambia la carpeta
de resultados. `HTTP_CONNECT_TIMEOUT` y `HTTP_TIMEOUT` acotan las solicitudes HTTP (3 y 40 s).

#### Reproducir la issue #10 desde un entorno limpio

El archivo [`scripts/compose.pruebas.yml`](scripts/compose.pruebas.yml) permite levantar un proyecto
independiente con volúmenes nuevos y solo el Gateway publicado en un puerto local libre asignado
por Docker. Desde la raíz, con `.env` configurado, en Bash/Git Bash:

```bash
export COMPOSE_PROJECT_NAME="issue10-$(date +%s)"
export COMPOSE_PATH_SEPARATOR=';'
export COMPOSE_FILE='docker-compose.yml;scripts/compose.pruebas.yml'
docker compose up -d --build --wait
# Cada script es autónomo; puede elegirse cualquiera sin ejecutar los anteriores.
bash scripts/p05-reintentos.sh
bash scripts/p07-compensacion.sh
bash scripts/p09-grpc.sh
bash scripts/p10-go-caido.sh
```

Para conservar las evidencias versionadas durante una repetición, anteponga
`EVIDENCIAS_DIR=target/repeticion` al comando del script. Al terminar, `docker compose down`
detiene ese proyecto; `docker compose down -v` también elimina sus datos de prueba.
El nombre de proyecto generado permite que una nueva ejecución empiece con volúmenes nuevos.

Las pruebas P01-P08 de la actividad anterior, con sus scripts, evidencias e informe, están en [actividad-anterior/](actividad-anterior/README.md). Usan otra numeración y no corresponden a las de este reto. Sus scripts describen el sistema de entonces y no están verificados contra el actual: un pedido ya no queda confirmado al crearlo ni descuenta stock.

## Recuperación de componentes

### Una instancia de servicio

Sirve igual para cualquier servicio de Compose (`servicio-productos-1`, `servicio-productos-2`, `servicio-pedidos`, `api-gateway`). Ejemplo con la instancia 2 de productos:

```bash
docker compose stop servicio-productos-2     # parada ordenada: Eureka la marca DOWN a los ~2 s
docker compose start servicio-productos-2    # vuelve a registrarse sola (~20-40 s)
docker compose ps                            # debe figurar (healthy)
docker compose logs servicio-productos-2     # diagnóstico
docker compose restart servicio-pedidos      # reiniciar un servicio
```

- Con la instancia detenida, el Gateway reparte las solicitudes entre las restantes. Los `GET` que lleguen a la instancia caída se reintentan en otra.
- Con `docker compose stop`, la instancia avisa a Eureka y la marca `DOWN` a los ~2 s, y el Gateway deja de enviarle tráfico en pocos segundos. Eureka no la retira del registro de inmediato: sigue apareciendo hasta los ~25 s.
- Si la instancia cae de forma abrupta (sin avisar, por ejemplo `docker compose kill servicio-productos-2`), Eureka la expulsa a los ~24-27 s, pero el Gateway deja de enviarle solicitudes en ~2 s gracias al health-check del LoadBalancer, que consulta `/actuator/health` de cada instancia cada 2 s. En la prueba P03 de la [actividad anterior](actividad-anterior/informe-pruebas.md) no hubo errores con este ajuste (sin él hubo entre 8 y 11 de ~130). Una escritura que caiga en la instancia en esos ~2 s puede fallar, y el cliente debe reintentarla (ver [docs/arquitectura.md](docs/arquitectura.md#eureka-configuración-y-tiempos-de-detección)).
- Los contenedores no tienen reinicio automático: una instancia caída hay que iniciarla con `docker compose start`.
- Si `servicio-productos` no tiene ninguna instancia registrada, `servicio-pedidos` responde `503` al crear pedidos.

### servicio-pagos

```bash
docker compose stop servicio-pagos     # POST /pedidos responde 503 sin crear nada
docker compose start servicio-pagos    # se recupera sin reiniciar servicio-pedidos
docker compose ps                      # servicio-pagos debe figurar (healthy)
```

Mientras no responda (o si supera el deadline de 2 s, o devuelve un error gRPC), `POST /pedidos` responde `503` sin guardar el pedido ni su comando; las consultas de pedidos y el resto de la Saga siguen funcionando. Cuando vuelve, `servicio-pedidos` se reconecta sin reiniciarse; la primera solicitud puede responder todavía `503`.

Que pagos figure `healthy` comprueba gRPC y PostgreSQL, pero no el consumo de RabbitMQ.
Para diagnosticar un pedido que sigue pendiente, revisar además `pagos.comandos` (un consumidor),
sus colas `.retry` y `.dlq`, los logs y los registros de [pagos por pedido y correlación](servicio-pagos/README.md#seguir-un-cobro-por-pedido-y-correlación).
Un outbox enviado confirma la publicación, no la finalización de la Saga.

Los fallos transitorios admiten tres reintentos, con 5 s de espera por reintento; un rechazo
por saldo insuficiente compensa sin reintentos. Si el comando agota los intentos y llega a
DLQ, no hay recuperación automática de esa Saga: corregir la causa e inspeccionar el mensaje
antes de reenviarlo. [P05](docs/evidencias/P05/README.md) muestra una recuperación asistida
conservando el comando original. [P07](docs/evidencias/P07/README.md),
[P09](docs/evidencias/P09/README.md) y [P10](docs/evidencias/P10/README.md) documentan
compensación, validación y caída de Go, respectivamente.

### RabbitMQ

```bash
docker compose stop rabbitmq     # los servicios siguen respondiendo por el Gateway
docker compose start rabbitmq    # lo recupera
docker compose ps                # rabbitmq debe figurar (healthy)
```

La caída del broker no cambia `/actuator/health` de los servicios Java (`management.health.rabbit.enabled=false`). El broker no interviene en `POST /pedidos`, que sigue respondiendo `202` (con `servicio-pagos` disponible): el comando queda pendiente en el outbox y se publica cuando el broker vuelve. Para ver los pendientes y el estado de las colas:

```bash
docker compose exec primary sh -c 'psql -U "$POSTGRES_USER" -d pedidos_db -c "SELECT id, tipo, creado_en FROM outbox WHERE enviado_en IS NULL ORDER BY id;"'
docker compose exec -T rabbitmq rabbitmqctl list_queues name messages_ready messages_unacknowledged consumers
```

### Consumidor de inventario (`servicio-productos`)

Si se necesita detener solo el procesamiento de `inventario.comandos` sin apagar la API REST de productos (escenarios P02 y P03), se recrean las dos instancias con `SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=false` y luego se vuelve a `true`:

```bash
# Pausar el consumidor en ambas instancias (REST sigue respondiendo 200; inventario.comandos queda con 0 consumidores)
SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=false docker compose up -d --no-deps --force-recreate servicio-productos-1 servicio-productos-2
docker compose exec -T rabbitmq rabbitmqctl list_queues name messages_ready consumers

# Reactivar el consumidor: los mensajes pendientes se drenan y los pedidos convergen
SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=true docker compose up -d --no-deps --force-recreate servicio-productos-1 servicio-productos-2
docker compose exec -T rabbitmq rabbitmqctl list_queues name messages_ready consumers
```

Para revisar mensajes descartados por formato inválido o reintentos agotados, inspeccione `inventario.comandos.dlq` en http://127.0.0.1:15672 (*Queues and Streams* → `inventario.comandos.dlq` → *Get messages* con *Ack Mode* en `Nack message requeue true` para no eliminar el mensaje) y el estado de `outbox` o `mensaje_procesado` en `productos_db`.

### Una réplica PostgreSQL

Con una réplica detenida las lecturas continúan por la otra: `persistence-routing` la excluye de la rotación y, si no queda ninguna, lee del primario. Para recuperarla:

```bash
docker compose stop replica1                # provoca la caída (omitir si la réplica ya está detenida)
docker compose start replica1               # la recupera
docker compose ps                           # replica1 debe figurar (healthy)
docker compose exec primary sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "SELECT application_name, state, sent_lsn, replay_lsn FROM pg_stat_replication;"'
```

`pg_stat_replication` debe mostrar `replica1` y `replica2` en estado `streaming`. La réplica recibe del primario el WAL que se generó mientras estaba detenida (lo conserva su slot de replicación) y el módulo la devuelve a la rotación cuando responde, sigue en recuperación y su retraso es aceptable: entre 3 y 12 s tras el arranque en la prueba P08 de la actividad anterior. El estado se sigue con `docker compose logs servicio-pedidos | grep "DB health"`. [`actividad-anterior/scripts/p08-recuperacion.sh`](actividad-anterior/scripts/p08-recuperacion.sh) automatiza y documenta este procedimiento.

**Réplica irrecuperable.** Si el slot de la réplica se invalidó (`wal_status = lost`, por superar `max_slot_wal_keep_size = 1GB` mientras estaba caída), no puede ponerse al día y hay que reconstruirla. Se borra solo el volumen de esa réplica:

```bash
docker compose exec primary sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "SELECT slot_name, active, wal_status FROM pg_replication_slots;"'
docker compose rm -sf replica1
docker volume ls                        # buscar el volumen de replica1: <proyecto>_replica1_data
docker volume rm <proyecto>_replica1_data
echo "SELECT pg_drop_replication_slot('replica1'); SELECT pg_create_physical_replication_slot('replica1', true);" | docker compose exec -T primary sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB"'
docker compose up -d replica1
```

El prefijo `<proyecto>` es el nombre del proyecto de Compose, normalmente el nombre de la carpeta del repositorio.

### El primario PostgreSQL

No hay promoción automática de una réplica (queda fuera del alcance). Con el primario detenido fallan las escrituras y las lecturas críticas. Se recupera con `docker compose start primary` y se comprueba con `docker compose ps` y la consulta de `pg_stat_replication` de arriba.

### Reiniciar desde cero

```bash
docker compose down -v
docker compose up -d --build --wait
```

También es necesario si el entorno se creó antes de este esquema de bases y roles (por ejemplo, sin `pagos_db`), o si se cambiaron las claves del `.env` después del primer arranque.

## Solución de problemas

| Síntoma | Causa y solución |
|---|---|
| `Defina ... en el archivo .env` | Falta el `.env` o una de las claves. Ver [Configuración](#configuración) |
| `ports are not available` | Puerto del host ocupado. Cambiarlo en `.env` (los de PostgreSQL, 5432-5434, no se cambian ahí: liberarlos) |
| No se puede entrar a la interfaz de RabbitMQ | Si se cambiaron `RABBITMQ_USER` o `RABBITMQ_PASSWORD` después del primer arranque, `docker compose down -v` |
| `curl` se cuelga con `localhost` | Usar `127.0.0.1` (Windows con Docker Desktop) |
| `docker compose up --wait` termina con un contenedor `unhealthy` | `docker compose logs <servicio>`. Si la base se creó con claves anteriores, `docker compose down -v` |
| Un servicio no aparece en Eureka | Esperar ~30 s tras el arranque (registro y consulta cada 5 s) y revisar `docker compose logs <servicio>` |
| `POST /api/pedidos` responde `503` con `El servicio de pagos no está disponible` | Revisar que `servicio-pagos` esté levantado y saludable (`docker compose ps`), en la red de `servicio-pedidos` y escuchando en `PAGOS_GRPC_DIRECCION` |

## Entregables y documentación

| Entregable | Dónde |
|---|---|
| Código y despliegue | Este repositorio; `docker-compose.yml` |
| README técnico y diagrama de arquitectura | Este archivo y [docs/diagrama-arquitectura.md](docs/diagrama-arquitectura.md) |
| Arquitectura y decisiones de diseño | [docs/arquitectura.md](docs/arquitectura.md) |
| Diseño de la arquitectura orientada a eventos | [docs/diseno-eventos.md](docs/diseno-eventos.md) y [contrato gRPC](proto/pagos/v1/pagos.proto) |
| API REST | [docs/api.md](docs/api.md) |
| Colección de solicitudes | [requests/](requests/README.md) |
| Librería de persistencia | [persistence-routing/README.md](persistence-routing/README.md) |
| Servicio Go, datos de ejemplo, invocación gRPC y pruebas | [servicio-pagos/README.md](servicio-pagos/README.md) |
| Evidencias P01–P10 | [docs/evidencias/](docs/evidencias/) |
| Material de referencia | [Pruebas de replicación PostgreSQL](docs/referencia/pg-pruebas-replicacion.md) y [Replicación y sincronización en PostgreSQL](docs/referencia/replicacion-y-sincronizacion.md) |
| Actividad anterior (plan, informe P01-P08, evidencias y scripts) | [actividad-anterior/](actividad-anterior/README.md) |
| Video de la entrega | [Enlace](https://drive.google.com/file/d/1XXLAioPeyZ9-QTZc2MGaS2HyqDDfqI9k/view?usp=sharing) |
| PDF y participación | Entregados en la plataforma del curso; la participación de cada integrante está en [Equipo](#equipo) |

Estos documentos describen el sistema implementado. Las evidencias de las diez pruebas P01–P10
ya están en `docs/evidencias/`, con resultados y conclusiones por prueba.

### Colección de solicitudes

Ejemplos de todas las operaciones a través del Gateway, con casos de error y verificación del sistema, en [requests/](requests/README.md). Son archivos `.http` que se usan con VS Code (extensión REST Client) o con IntelliJ. La documentación de cada operación está en [docs/api.md](docs/api.md).

## Limitaciones conocidas

- Sin failover del primario PostgreSQL ni transacciones distribuidas: la consistencia entre servicios es eventual, mediante la Saga.
- La Saga no tiene timeout.
- La validación del medio de pago no reserva saldo: puede dejar de haber fondos antes del cobro, y entonces se compensa.
- Los pagos son simulados, sin integración bancaria. gRPC usa HTTP/2 sin TLS en este laboratorio.
- Un comando agotado en DLQ requiere intervención; no hay un redespacho automático desde DLQ ni timeout de Saga que cierre ese pedido.
- El Gateway no tiene autenticación y Eureka es un servidor único, sin alta disponibilidad: es un laboratorio, no un despliegue de producción.
- La replicación es asíncrona: una lectura ordinaria puede no ver una escritura reciente (por eso existen las lecturas críticas).
- La retención de WAL por slots puede acumular espacio en el primario mientras una réplica está caída (tope: 1 GB).
- Si una instancia de servicio se cae sin avisar, el Gateway deja de elegirla en ~2 s (health-check); en ese intervalo una escritura dirigida a ella puede fallar (P03 de la actividad anterior). `servicio-pedidos` no usa health-check: en sus llamadas a `servicio-productos` solo reintenta los `GET`.

El detalle y los casos observados están en [docs/arquitectura.md](docs/arquitectura.md), [docs/api.md](docs/api.md#limitaciones-de-la-saga) y la sección *Limitaciones observadas* del [informe de la actividad anterior](actividad-anterior/informe-pruebas.md).

## Colaboración

Ver [CONTRIBUTING.md](CONTRIBUTING.md).
