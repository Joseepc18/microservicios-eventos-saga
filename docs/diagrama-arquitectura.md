# Diagrama de arquitectura

> Las referencias a pruebas P01-P08 corresponden a la [actividad anterior](../actividad-anterior/README.md), no a las pruebas del reto actual.

Los diagramas están en [Mermaid](https://mermaid.js.org/), que GitHub dibuja directamente. Describen lo que levanta `docker-compose.yml`. El texto de cada decisión está en [arquitectura.md](arquitectura.md).

## Componentes, puertos y redes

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

Cómo leerlo:

- **gRPC:** `servicio-pedidos` llama a `servicio-pagos:9090` (`ValidarMedioPago`, sin TLS ni Eureka) antes de crear un pedido.
- **Líneas punteadas hacia Eureka:** descubrimiento. Cada aplicación se registra en Eureka y envía un latido cada 5 s. El Gateway y `servicio-pedidos` copian el registro cada 5 s y eligen la instancia con su copia local, por lo que Eureka no está en el camino de cada solicitud.
- **Líneas gruesas:** escrituras y lecturas críticas, que van al primario.
- **Líneas finas hacia las réplicas:** lecturas ordinarias (`@Transactional(readOnly = true)`), repartidas por turnos entre `replica1` y `replica2`. Si ninguna réplica está apta, el módulo las degrada al primario.
- **Redes:** el Gateway y Eureka solo están en `red_app`; PostgreSQL solo en `red_datos`; RabbitMQ solo en `red_mensajeria`; los servicios Java de negocio están en las tres. Pagos está en datos y mensajería, sin Eureka. El Gateway no puede llegar a la base de datos ni al broker.
- **RabbitMQ:** los tres servicios (`servicio-pedidos`, las dos instancias de `servicio-productos` y `servicio-pagos`) publican mediante outbox y consumen sus colas.
- **Puertos:** los números "host" son los publicados en la máquina del usuario (los de las aplicaciones y RabbitMQ se cambian en `.env`; los de PostgreSQL están fijos en `docker-compose.yml`). Dentro de Compose, cada contenedor usa su puerto interno (el mismo número en las aplicaciones y `5432` en los tres nodos de PostgreSQL).

| Componente | Nombre en Compose | Puerto en el host | Puerto interno |
|---|---|---|---|
| Eureka | `discovery-server` | 8761 (`EUREKA_PORT`) | 8761 |
| Gateway | `api-gateway` | 8080 (`GATEWAY_PORT`) | 8080 |
| servicio-productos, instancia 1 | `servicio-productos-1` | 8081 (`PRODUCTOS_1_PORT`) | 8081 |
| servicio-productos, instancia 2 | `servicio-productos-2` | 8082 (`PRODUCTOS_2_PORT`) | 8082 |
| servicio-pedidos | `servicio-pedidos` | 8083 (`PEDIDOS_PORT`) | 8083 |
| servicio-pagos (Go/gRPC) | `servicio-pagos` | 9090 (`PAGOS_GRPC_PORT`) | 9090 |
| PostgreSQL primario | `primary` | 5432 | 5432 |
| PostgreSQL réplica 1 | `replica1` | 5433 | 5432 |
| PostgreSQL réplica 2 | `replica2` | 5434 | 5432 |
| RabbitMQ (AMQP) | `rabbitmq` | 5672 (`RABBITMQ_PORT`) | 5672 |
| RabbitMQ (administración) | `rabbitmq` | 15672 (`RABBITMQ_UI_PORT`) | 15672 |

## Enrutamiento de persistencia

Lo decide el módulo [`persistence-routing`](../persistence-routing/README.md) cuando la transacción pide su conexión. Los servicios solo anotan sus métodos.

```mermaid
flowchart LR
    tx["Método de servicio"] --> tipo{"Tipo de transacción"}
    tipo -->|"@Transactional<br/>escritura"| primario["primary"]
    tipo -->|"sin transacción"| primario
    tipo -->|"@Transactional(readOnly = true)<br/>con @ReadFromPrimary"| primario
    tipo -->|"@Transactional(readOnly = true)<br/>lectura ordinaria"| aptas{"¿Hay réplicas aptas?"}
    aptas -->|"sí: round-robin"| replicas["replica1 o replica2"]
    aptas -->|"no: lectura degradada"| primario
```

Una réplica está apta si responde, sigue en modo recuperación (no fue promovida) y su retraso no supera 10 s. La lectura crítica es `GET /pedidos/{id}?consistencia=fuerte` de `servicio-pedidos` (`@ReadFromPrimary`), la que usa el cliente justo después de crear el pedido; sin el parámetro, la misma consulta es ordinaria y va a una réplica.

## Secuencia: crear un pedido

`POST /api/pedidos` valida el medio de pago por gRPC antes de responder `202` y continúa la Saga por mensajería entre los tres participantes (`servicio-pedidos`, `servicio-productos` y `servicio-pagos`).

```mermaid
sequenceDiagram
    autonumber
    actor C as Cliente
    participant GW as api-gateway
    participant PE as servicio-pedidos
    participant PR as servicio-productos
    participant DBP as primary (pedidos_db)
    participant MQ as rabbitmq
    participant PG as servicio-pagos

    C->>GW: POST /api/pedidos con productoId, cantidad y medioPagoId
    GW->>PE: POST /pedidos (lb://servicio-pedidos, sin el prefijo /api)
    PE->>PR: GET /productos/{id} (precio, por nombre lógico)
    PR-->>PE: 200 (404 si no existe)
    PE->>PG: ValidarMedioPago (gRPC, deadline 2 s)
    PG-->>PE: valido (422 si no lo es, 503 ante error o timeout)
    PE->>DBP: una transacción: pedido PENDIENTE, historial y outbox
    PE-->>GW: 202 con Location
    GW-->>C: 202 PENDIENTE

    PE->>MQ: despachador: inventario.comando.reservar
    MQ-->>PE: confirmación (el mensaje queda como enviado)
    MQ->>PR: inventario.comandos
    PR->>MQ: inventario.evento.reservado
    MQ->>PE: pedidos.eventos
    PE->>DBP: INVENTARIO_RESERVADO y comando de cobro en el outbox
    PE->>MQ: pago.comando.procesar
    MQ->>PG: pagos.comandos

    alt cobro aprobado
        PG->>MQ: pago.evento.aprobado
        MQ->>PE: pedidos.eventos
        PE->>DBP: CONFIRMADO
    else cobro rechazado
        PG->>MQ: pago.evento.rechazado
        MQ->>PE: pedidos.eventos
        PE->>DBP: COMPENSANDO y comando de liberación en el outbox
        PE->>MQ: inventario.comando.liberar
        MQ->>PR: inventario.comandos
        PR->>MQ: inventario.evento.liberado
        MQ->>PE: pedidos.eventos
        PE->>DBP: RECHAZADO
    end

    C->>GW: GET /api/pedidos/{id}?consistencia=fuerte
    GW->>PE: GET /pedidos/{id}?consistencia=fuerte
    PE->>DBP: lectura crítica (@ReadFromPrimary)
    PE-->>C: 200 con estado, motivo e historial
```

Puntos que conviene recordar:

- `servicio-pedidos` no abre una transacción durante las llamadas HTTP y gRPC.
- Si la validación del medio de pago no termina bien, no se guarda nada: ni pedido ni mensaje.
- El cambio de estado y el mensaje que provoca se guardan juntos (Transactional Outbox): no puede ocurrir uno sin el otro.
- La entrega es "al menos una vez"; el consumidor descarta los `eventId` repetidos.
- La consulta final va al primario porque una réplica con retraso podría no tener el pedido o su último estado.
