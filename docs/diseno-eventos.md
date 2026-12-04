# Diseño de la arquitectura orientada a eventos

Estado: **implementado**. Están hechas la infraestructura base, `servicio-pedidos` (cliente gRPC de validación con `422` y `503`, Saga orquestada, Outbox, consumo idempotente, reintentos y DLQ), `servicio-productos` (reserva y liberación de inventario por mensajería, Outbox con `FOR UPDATE SKIP LOCKED`, consumo idempotente, reintentos, DLQ y retiro de `PATCH /stock*`), `servicio-pagos` en Go (validación gRPC, cobros por mensajería, Outbox e idempotencia) y las pruebas P01, P02, P03, P04, P06 y P08 con sus evidencias. Faltan las pruebas experimentales restantes (P05, P07, P09 y P10) y los entregables finales. El contrato está en [`proto/pagos/v1/pagos.proto`](../proto/pagos/v1/pagos.proto); [datos, comandos y pruebas de pagos](../servicio-pagos/README.md).

## 1. Proceso de negocio

Un cliente crea un pedido: se reserva el inventario y se cobra con un medio de pago simulado. Si el cobro se rechaza, la reserva se libera y el pedido queda rechazado.

| Servicio | Responsabilidad | Datos de los que es autoridad |
|---|---|---|
| `servicio-pedidos` (Java) | Registra pedidos y **orquesta** la Saga | `pedidos_db`: pedidos, transiciones, outbox, mensajes procesados |
| `servicio-productos` (Java) | Catálogo, reserva y liberación de inventario | `productos_db`: productos, reservas, outbox, mensajes procesados |
| `servicio-pagos` (Go, nuevo) | Valida medios de pago y procesa cobros simulados | `pagos_db`: medios de pago, cobros, outbox, mensajes procesados |

Ningún servicio accede a la base de otro.

**Saga por orquestación.** El estado del proceso queda en un solo lugar, se consulta con una sola solicitud y la compensación se decide en un único punto. El costo es que `servicio-pedidos` conoce los pasos del proceso.

### Reglas

- La reserva descuenta stock de forma atómica y falla si no alcanza. Hay como máximo una reserva por pedido.
- Liberar una reserva repone el stock una sola vez.
- La validación comprueba que el medio de pago exista, esté activo y que el monto no supere su límite por operación.
- El cobro comprueba el saldo disponible en el momento de cobrar. Hay como máximo un cobro por pedido.

La validación y el cobro verifican cosas distintas. Por eso un pedido con un medio de pago válido pero sin saldo supera la validación, reserva inventario y falla al cobrar, lo que obliga a compensar.

## 2. Comunicación

| Interacción | Protocolo | Tipo | Motivo |
|---|---|---|---|
| Cliente → Gateway → `servicio-pedidos` | REST | Síncrona | Entrada HTTP existente |
| `servicio-pedidos` → `servicio-productos`: precio del producto | REST | Síncrona | Se necesita el precio para calcular el total antes de continuar |
| `servicio-pedidos` → `servicio-pagos`: validar medio de pago | gRPC | Síncrona | Si el medio no sirve, no tiene sentido iniciar el proceso |
| Reserva, cobro, liberación y sus resultados | RabbitMQ | Asíncrona | Deben completarse aunque un participante esté caído |

Las operaciones HTTP actuales `PATCH /productos/{id}/stock` y `/stock/reponer` se reemplazan por los comandos de inventario, para no duplicar la operación.

## 3. Flujo y estados

```mermaid
sequenceDiagram
    participant C as Cliente
    participant P as servicio-pedidos
    participant I as servicio-productos
    participant G as servicio-pagos

    C->>P: POST /pedidos
    P->>I: GET /productos/{id} (REST)
    P->>G: ValidarMedioPago (gRPC)
    P-->>C: 202 PENDIENTE
    P->>I: inventario.comando.reservar
    I->>P: inventario.evento.reservado
    P->>G: pago.comando.procesar
    alt cobro aprobado
        G->>P: pago.evento.aprobado
        Note over P: CONFIRMADO
    else cobro rechazado
        G->>P: pago.evento.rechazado
        P->>I: inventario.comando.liberar
        I->>P: inventario.evento.liberado
        Note over P: RECHAZADO
    end
```

Las flechas de mensajería pasan por RabbitMQ.

| Estado del pedido | Significado | Siguiente |
|---|---|---|
| `PENDIENTE` | Creado; esperando la reserva | `INVENTARIO_RESERVADO` o `RECHAZADO` (sin stock) |
| `INVENTARIO_RESERVADO` | Reservado; esperando el cobro | `CONFIRMADO` o `COMPENSANDO` |
| `COMPENSANDO` | Cobro rechazado; esperando la liberación | `RECHAZADO` |
| `CONFIRMADO` | Éxito | Final |
| `RECHAZADO` | Fallo, sin efectos pendientes | Final |

Cada transición es condicional (`UPDATE ... WHERE estado = <esperado>`) y se registra en el historial del pedido.

### API

| Operación | Respuesta |
|---|---|
| `POST /pedidos` con `{"productoId", "cantidad", "medioPagoId"}` | `202` con el pedido `PENDIENTE` |
| Producto inexistente | `404`, sin crear el pedido |
| Medio de pago no válido | `422`, sin crear el pedido |
| `servicio-pagos` o `servicio-productos` no disponible | `503`, sin crear el pedido |
| `GET /pedidos/{id}?consistencia=fuerte` | Estado, motivo e historial de transiciones |

La llamada gRPC usa un deadline de 2 s. Ante error o timeout nunca se asume que el medio de pago es válido.

### Validación gRPC entre `servicio-pedidos` y `servicio-pagos`

| Aspecto | Valor |
|---|---|
| Nombre del servicio en Compose | `servicio-pagos` (sin Eureka) |
| Puerto gRPC | `9090` interno (`servicio-pagos:9090`, publicado en el host con `PAGOS_GRPC_PORT`) |
| Transporte | HTTP/2 sin TLS |
| Redes | `red_mensajeria` y `red_datos` (`servicio-pedidos` está en ambas) |
| Método | `pagos.v1.ValidacionPagos/ValidarMedioPago` |
| Rechazo de negocio | Estado gRPC `OK` con `valido=false` y su `motivo` (`422` en HTTP) |
| Fallo (por ejemplo, la base no responde) | Estado gRPC de error; nunca `valido=true` (`503` en HTTP) |
| Tiempo de respuesta | Deadline del cliente de 2 s; consulta al primario en pagos con timeout de 1 s (respeta deadlines menores) |
| `correlation_id` | UUID del pedido en texto; aparece en los logs de ambos servicios |

La dirección se puede cambiar con la variable `PAGOS_GRPC_DIRECCION` de `servicio-pedidos` (por defecto `servicio-pagos:9090`). Pedidos no declara `depends_on` hacia `servicio-pagos`: arranca y atiende consultas aunque esté detenido.

## 4. Mensajería

### Formato

```json
{
  "eventId": "uuid",
  "tipo": "inventario.comando.reservar",
  "fecha": "2026-12-02T15:00:00Z",
  "correlationId": "uuid",
  "datos": {}
}
```

`eventId` identifica el mensaje y no cambia al reenviarlo. `correlationId` se genera por pedido y aparece en los logs de los tres servicios. El consumidor decide qué hacer según `tipo`, no según la routing key, que cambia al reintentar.

| `tipo` (igual a la routing key) | Emisor | Consumidor | `datos` |
|---|---|---|---|
| `inventario.comando.reservar` | pedidos | productos | `pedidoId`, `productoId`, `cantidad` |
| `inventario.comando.liberar` | pedidos | productos | `pedidoId` |
| `inventario.evento.reservado` | productos | pedidos | `pedidoId` |
| `inventario.evento.rechazado` | productos | pedidos | `pedidoId`, `motivo` |
| `inventario.evento.liberado` | productos | pedidos | `pedidoId` |
| `pago.comando.procesar` | pedidos | pagos | `pedidoId`, `medioPagoId`, `montoCentavos` |
| `pago.evento.aprobado` | pagos | pedidos | `pedidoId`, `cobroId` |
| `pago.evento.rechazado` | pagos | pedidos | `pedidoId`, `motivo` |

Reglas del formato, comunes a los tres servicios:

- El cuerpo es un objeto JSON plano en UTF-8, sin cabeceras de tipos de Java. Los cinco campos del sobre son obligatorios y `datos` es siempre un objeto.
- `eventId` y `correlationId` son UUID en texto. Cada mensaje nuevo lleva su propio `eventId`; un evento de respuesta **copia el `correlationId` del comando** que lo origina.
- `fecha` va en ISO 8601 con zona (`Z` o desplazamiento). `tipo` tiene como máximo 80 caracteres.
- En `datos`, `pedidoId`, `productoId`, `cantidad` y `montoCentavos` son números enteros JSON (`7`; no `"7"` ni `7.0`), y `medioPagoId` y `motivo`, texto. `montoCentavos` puede no caber en 32 bits.
- `motivo` es el texto que verá el cliente: `servicio-pedidos` lo recorta a 255 caracteres y, si falta, pone uno por defecto. No usa `cobroId`.
- Al publicar: `content_type=application/json`, mensaje persistente y `message_id` igual al `eventId`.

### Topología

Exchange principal `saga.exchange` (topic) y exchange de descartes `saga.dlx` (direct). Los dos son durables, sin auto-delete y no internos, y no llevan argumentos. Todas las colas son durables, no exclusivas y sin auto-delete, de tipo clásico (el predeterminado).

| Cola | Binding | Consumidor |
|---|---|---|
| `inventario.comandos` | `inventario.comando.*` | `servicio-productos` (dos instancias que compiten) |
| `pagos.comandos` | `pago.comando.*` | `servicio-pagos` |
| `pedidos.eventos` | `inventario.evento.*`, `pago.evento.*` | `servicio-pedidos` |

Cada cola tiene además:

- `<cola>.retry`: sin consumidores, con TTL de 5 s. Al vencer, devuelve el mensaje a `<cola>` por el exchange por defecto.
- `<cola>.dlq`: recibe desde el exchange `saga.dlx` (direct) con la routing key `<cola>`.

Argumentos de las colas (deben ser idénticos en Java y en Go; si difieren, RabbitMQ rechaza la declaración):

| Cola | Argumentos |
|---|---|
| `<cola>` | `x-dead-letter-exchange=saga.dlx`, `x-dead-letter-routing-key=<cola>` |
| `<cola>.retry` | `x-message-ttl=5000`, `x-dead-letter-exchange=""`, `x-dead-letter-routing-key=<cola>` |
| `<cola>.dlq` | Ninguno |

Cada servicio declara al arrancar la topología completa, con los mismos argumentos, para que las colas existan aunque su consumidor todavía no haya arrancado. Colas durables, mensajes persistentes, publisher confirms y publicación `mandatory`.

### ACK, reintentos y DLQ

1. En una sola transacción: registrar `eventId`, `tipo`, `fecha` y `correlationId`, aplicar el efecto y guardar la respuesta en el outbox.
2. Después del commit, ACK.
3. Si el `eventId` ya estaba registrado, ACK sin repetir el efecto.
4. Fallo transitorio: publicar una copia en `<cola>.retry` con el contador `x-intentos`, esperar la confirmación y hacer ACK del original. Máximo 3 reintentos.
5. Fallo permanente o reintentos agotados: `nack` sin reencolar, que lo envía a la DLQ.

`x-intentos` es una cabecera entera: no está en la primera entrega (vale 0) y cada copia lleva el valor anterior más uno; con 3 ya no se reintenta. La copia tiene el mismo cuerpo, es persistente y se publica en el exchange por defecto (`""`) con routing key `<cola>.retry`, con confirmación y `mandatory`. Si no se puede publicar, el original vuelve a `<cola>` (`nack` con reencolado) **después de una pausa** de 5 s: sin la copia el contador no avanza y el mensaje giraría sin freno.

Un rechazo de negocio (sin stock, sin saldo) **no** es un fallo: genera su evento de rechazo y se hace ACK.

## 5. Transactional Outbox

Los tres servicios publican mediante outbox, porque todos cambian estado y deben emitir un mensaje como consecuencia.

- El cambio de negocio y la fila de outbox se guardan en la misma transacción.
- Un despachador lee las filas pendientes cada segundo con `FOR UPDATE SKIP LOCKED` (hay dos instancias de productos), publica y las marca como enviadas **solo** tras la confirmación del broker.
- Un mensaje devuelto por no tener ruta no se marca como enviado.
- Si el proceso cae después de publicar y antes de marcar, el mensaje se publica otra vez con el mismo `eventId`; el consumidor lo descarta como duplicado.

## 6. Infraestructura

- Docker Compose suma `rabbitmq` (con la interfaz de administración) y `servicio-pagos`.
- `pagos_db` y el rol `pagos_app` se agregan a `database/primary-init.sh`. El script solo corre con el volumen vacío: hay que recrear el entorno con `docker compose down -v`.
- `servicio-pagos` no se registra en Eureka; se localiza por su nombre en Compose (gRPC en `servicio-pagos:9090`).
- Los consumidores y el despachador usan siempre el primario.
- Los tres servicios se reconectan a RabbitMQ sin reiniciarse; `servicio-pagos` sigue atendiendo gRPC aunque el broker esté caído.
- **Deshabilitar `management.health.rabbit.enabled` en los servicios Java.** El Gateway consulta `/actuator/health`: con el indicador activo, al caer RabbitMQ los servicios se verían caídos, el Gateway dejaría de enviarles solicitudes y no se podría demostrar P08.

## 7. Cómo se provocará cada prueba

| Prueba | Procedimiento |
|---|---|
| P01 Flujo exitoso | Pedido con medio de pago con saldo |
| P02 Consumidor caído | Reiniciar `servicio-productos` con el consumidor apagado, crear un pedido y observar `inventario.comandos` |
| P03 Recuperación | Reiniciar con el consumidor encendido y verificar que el pedido llega a `CONFIRMADO` |
| P04 Duplicado | Republicar un mensaje con el mismo `eventId` |
| P05 Fallo transitorio | Medio de pago de prueba que falla los dos primeros intentos |
| P06 Mensaje no procesable | Publicar un mensaje mal formado y verificar la DLQ |
| P07 Compensación | Medio de pago válido pero sin saldo |
| P08 Broker caído | Detener RabbitMQ, crear un pedido, revisar el outbox y reiniciar |
| P09 gRPC | Seguir un pedido en los logs de pedidos y pagos |
| P10 Go caído | Detener `servicio-pagos` y crear un pedido: `503` sin cambios |

En P02 no se detiene el contenedor completo porque crear un pedido necesita el precio por REST. El consumidor se apaga con `SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=false` en las dos instancias; el resto del servicio sigue respondiendo.

## 8. Limitaciones previstas

- La Saga no tiene timeout: si un participante no vuelve, el pedido queda en un estado intermedio.
- La entrega es "al menos una vez"; la protección contra duplicados la ponen los consumidores.
- No se garantiza el orden de los mensajes entre reintentos.
- La validación gRPC no reserva saldo: puede dejar de haber fondos antes del cobro, y en ese caso se compensa.

## 9. Puntos por confirmar con el equipo

- `PATCH /pedidos/{id}/cancelar` **se retiró**: cancelar un pedido confirmado exigiría un reembolso, que está fuera del alcance.
- El plazo del enunciado es contradictorio (7 días frente a un cronograma de 10).
