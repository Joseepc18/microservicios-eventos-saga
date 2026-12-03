# API REST

> Las referencias a pruebas P01-P08 corresponden a la [actividad anterior](../actividad-anterior/README.md), no a las pruebas del reto actual.

Cada operación de este documento tiene su solicitud de ejemplo en la [colección de solicitudes](../requests/README.md) (`requests/`), incluidos los casos de error.

## servicio-productos

Catálogo e inventario. Cada instancia escucha en su puerto (8081 y 8082 en el host); el acceso normal es por el Gateway:

| Desde | Base |
|---|---|
| Gateway (recomendado) | `http://127.0.0.1:8080/api/productos` |
| Instancia 1 (directo) | `http://127.0.0.1:8081/productos` |
| Instancia 2 (directo) | `http://127.0.0.1:8082/productos` |

El Gateway quita el prefijo `/api`: `/api/productos/1` llega al servicio como `/productos/1`.

### Header `X-Instance-Id`

**Todas** las respuestas (éxitos y errores) incluyen `X-Instance-Id` con el valor de `INSTANCE_ID` de la instancia que respondió (`productos-1` o `productos-2` en Compose). Sirve para comprobar el balanceo (P02) y el fallo de una instancia (P03).

```bash
curl -i http://127.0.0.1:8080/api/productos/1    # ver la línea X-Instance-Id
```

### Modelo

```json
{
  "id": 1,
  "nombre": "Laptop 14 pulgadas",
  "descripcion": "Laptop de 14 pulgadas, 16 GB de RAM",
  "precio": 749.90,
  "stock": 25
}
```

| Campo | Regla de validación (en `POST` y `PUT`) |
|---|---|
| `nombre` | obligatorio, no vacío, máximo 120 caracteres |
| `descripcion` | opcional, máximo 500 caracteres |
| `precio` | obligatorio, mayor o igual a 0, hasta 2 decimales |
| `stock` | obligatorio, entero mayor o igual a 0 |

Al iniciar, Flyway crea la tabla `producto` y carga 5 productos de ejemplo.

### Operaciones

| Método y ruta | Descripción | Éxito | Errores |
|---|---|---|---|
| `GET /productos` | Lista todos los productos | `200` | |
| `GET /productos/{id}` | Obtiene un producto | `200` | `404`, `400` (id no numérico) |
| `POST /productos` | Crea un producto | `201` + `Location` | `400` |
| `PUT /productos/{id}` | Reemplaza los datos de un producto | `200` | `400`, `404` |
| `DELETE /productos/{id}` | Elimina un producto | `204` | `404`, `409` |

La reserva y liberación de stock ya no tienen endpoints HTTP (`PATCH /productos/{id}/stock` y `/stock/reponer` fueron retirados): ocurren de forma asíncrona a través de los comandos `inventario.comando.reservar` e `inventario.comando.liberar` en RabbitMQ.

### Mensajería (`inventario.comandos`)

Las dos instancias de `servicio-productos` declaran la topología completa al arrancar y compiten por la cola `inventario.comandos` (`ackMode = MANUAL`):

- **`inventario.comando.reservar`:** descuenta stock atómicamente (`UPDATE ... WHERE stock >= cantidad`), registra una única reserva por `pedidoId` en `reserva_inventario` y guarda `inventario.evento.reservado` en `outbox`. Si el stock no alcanza o el producto no existe, no modifica stock y guarda `inventario.evento.rechazado` con su `motivo`.
- **`inventario.comando.liberar`:** pasa la reserva de `RESERVADA` a `LIBERADA` en una sentencia condicional, repone el stock una sola vez y guarda `inventario.evento.liberado` en `outbox`.
- **Idempotencia, reintentos y DLQ:** cada `eventId` se registra en `mensaje_procesado` dentro de la misma transacción; un comando repetido recibe ACK sin repetir el efecto. Fallos transitorios se reintentan hasta 3 veces por `inventario.comandos.retry` (TTL 5 s, cabecera `x-intentos`); mensajes mal formados, tipos desconocidos o reintentos agotados van a `inventario.comandos.dlq`.
- **Outbox:** cada instancia ejecuta el despachador cada segundo usando `FOR UPDATE SKIP LOCKED` para no publicar la misma fila a la vez.
- **P02 (consumidor apagado):** se puede iniciar ambas instancias con `SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=false` para pausar el consumo sin afectar el catálogo REST.

### Errores

Todos los errores usan el mismo cuerpo JSON:

```json
{
  "timestamp": "2026-11-18T21:30:00.123Z",
  "status": 404,
  "error": "Not Found",
  "message": "No existe el producto con id 99",
  "path": "/productos/99"
}
```

| Código | Cuándo |
|---|---|
| `400` | Validación fallida, JSON malformado o id no numérico. En validación, `message` lista los campos inválidos |
| `404` | El producto o la ruta no existen |
| `405` | Método HTTP no permitido en esa ruta |
| `409` | No se puede eliminar el producto porque tiene reservas asociadas |
| `415` | `Content-Type` no soportado (el cuerpo debe ser `application/json`) |
| `500` | Error inesperado (el detalle solo queda en el log del servicio) |

### Ejemplos

```bash
# Listar
curl http://127.0.0.1:8080/api/productos

# Crear
curl -X POST http://127.0.0.1:8080/api/productos \
  -H "Content-Type: application/json" \
  -d '{"nombre":"Cable HDMI","descripcion":"2 metros","precio":8.50,"stock":30}'

# Actualizar
curl -X PUT http://127.0.0.1:8080/api/productos/1 \
  -H "Content-Type: application/json" \
  -d '{"nombre":"Laptop 14 pulgadas","descripcion":"16 GB de RAM","precio":699.90,"stock":25}'

# Eliminar
curl -X DELETE http://127.0.0.1:8080/api/productos/6
```

### Persistencia

Cada instancia usa su propia base, `productos_db`, con el rol `productos_app`, a través del módulo [`persistence-routing`](../persistence-routing/README.md): las escrituras (`POST`, `PUT`, `DELETE`, consumidor de `inventario.comandos` y despachador del outbox) van al primario y las lecturas (`GET`, con `@Transactional(readOnly = true)`) se reparten por turnos entre `replica1` y `replica2`. La conexión se configura con `PERSISTENCE_ROUTING_*` en `docker-compose.yml`. Cada decisión queda en el log (`docker compose logs servicio-productos-1 | grep "DB route"`).

Como las réplicas se actualizan con un pequeño retraso, un `GET` inmediatamente después de un `POST`, `PUT` o una reserva por mensajería puede devolver todavía el dato anterior (o `404`, si es un producto recién creado). Es el comportamiento esperado de la replicación asíncrona; la reserva y liberación operan siempre en el primario.

## servicio-pedidos

Registro de pedidos y **orquestador de la Saga** ([diseño](diseno-eventos.md)). Para crear un pedido consulta el precio en `servicio-productos` por su nombre lógico de Eureka (`http://servicio-productos`, resuelto por Spring Cloud LoadBalancer) y valida el medio de pago contra `servicio-pagos` por gRPC; el resto del proceso avanza por mensajes de RabbitMQ.

> **Estado actual:** el flujo completo está integrado: `POST /pedidos` valida el medio de pago por gRPC contra `servicio-pagos` (`422` o `503` sin crear nada) y los tres participantes (`servicio-pedidos`, `servicio-productos` y `servicio-pagos`) ejecutan automáticamente la Saga por RabbitMQ (reserva, cobro y compensación). La [API gRPC de pagos y sus comandos](../servicio-pagos/README.md#invocar-grpc-y-reproducir-los-rechazos) también se puede probar por separado.

| Desde | Base |
|---|---|
| Gateway (recomendado) | `http://127.0.0.1:8080/api/pedidos` |
| Directo | `http://127.0.0.1:8083/pedidos` |

Igual que productos, todas las respuestas incluyen `X-Instance-Id` y el cuerpo de error es el mismo JSON uniforme (ver arriba).

### Modelo

```json
{
  "id": 1,
  "productoId": 1,
  "cantidad": 2,
  "total": 1499.80,
  "medioPagoId": "mp-demo-1",
  "estado": "RECHAZADO",
  "motivo": "Saldo insuficiente",
  "correlationId": "6f1a0d2e-8b0f-4a59-9a55-2f1f6f0c2a11",
  "fecha": "2026-12-02T22:30:00.123Z",
  "historial": [
    { "estadoAnterior": null, "estado": "PENDIENTE", "motivo": null, "fecha": "2026-12-02T22:30:00.130Z" },
    { "estadoAnterior": "PENDIENTE", "estado": "INVENTARIO_RESERVADO", "motivo": null, "fecha": "2026-12-02T22:30:02.010Z" },
    { "estadoAnterior": "INVENTARIO_RESERVADO", "estado": "COMPENSANDO", "motivo": "Saldo insuficiente", "fecha": "2026-12-02T22:30:03.200Z" },
    { "estadoAnterior": "COMPENSANDO", "estado": "RECHAZADO", "motivo": null, "fecha": "2026-12-02T22:30:04.050Z" }
  ]
}
```

- `historial` solo aparece en `GET /pedidos/{id}`.
- `total` es `precio × cantidad`, con el precio que devolvió `servicio-productos` al crear el pedido.
- `motivo` es `null` mientras no haya un rechazo.
- `correlationId` acompaña a todos los mensajes del pedido y aparece en los logs.
- `productoId` y `medioPagoId` son valores simples: no hay claves foráneas ni acceso a las tablas de otros servicios.

| Estado | Significado | Siguiente |
|---|---|---|
| `PENDIENTE` | Creado; esperando la reserva | `INVENTARIO_RESERVADO` o `RECHAZADO` (sin stock) |
| `INVENTARIO_RESERVADO` | Reservado; esperando el cobro | `CONFIRMADO` o `COMPENSANDO` |
| `COMPENSANDO` | Cobro rechazado; esperando la liberación | `RECHAZADO` |
| `CONFIRMADO` | Éxito | Final |
| `RECHAZADO` | Fallo, sin efectos pendientes | Final |

Los pedidos anteriores a la Saga los convierte la migración `V2`: `CREADO` pasa a `CONFIRMADO` y `CANCELADO` a `RECHAZADO`. No tienen `medioPagoId` ni `correlationId`.

### Operaciones

| Método y ruta | Descripción | Éxito | Errores |
|---|---|---|---|
| `POST /pedidos` | Valida el medio de pago, acepta el pedido e inicia la Saga | `202` + `Location` | `400`, `404`, `422`, `503` |
| `GET /pedidos/{id}` | Estado, motivo e historial. `?consistencia=fuerte` lo lee del primario (ver Persistencia) | `200` | `404`, `400` |
| `GET /pedidos` | Lista los pedidos, sin historial | `200` | |

No hay cancelación de pedidos: cancelar un pedido confirmado exigiría un reembolso, que está fuera del alcance.

#### `POST /pedidos`

```json
{ "productoId": 1, "cantidad": 2, "medioPagoId": "mp-demo-1" }
```

`productoId` debe ser positivo, `cantidad` un entero mayor o igual a 1 y `medioPagoId` un texto no vacío de hasta 64 caracteres. El total (`precio × cantidad`) no puede superar `999999999999.99`. Pasos:

1. `GET /productos/{id}` en `servicio-productos` para obtener el precio: `404` si el producto no existe.
2. [`ValidarMedioPago`](#validación-del-medio-de-pago-grpc) en `servicio-pagos` (gRPC): `422` si el medio no sirve para ese total y `503` si no se pudo comprobar.
3. En **una sola transacción**: guarda el pedido `PENDIENTE`, la primera línea del historial y el comando `inventario.comando.reservar` en el outbox.
4. Responde `202` con el pedido y `Location: /pedidos/{id}`.

Hasta el paso 3 no se guarda nada ni hay una transacción abierta.

El stock **no** se valida aquí: lo decide `servicio-productos` al reservar, y un rechazo deja el pedido `RECHAZADO` con su motivo. RabbitMQ no interviene en la solicitud: con el broker caído, `POST /pedidos` responde igual y el comando queda pendiente en el outbox.

| Código | Cuándo |
|---|---|
| `400` | Validación fallida, JSON malformado o total fuera de rango |
| `404` | El producto no existe (o, en `GET /pedidos/{id}`, el pedido) |
| `422` | `servicio-pagos` rechazó el medio de pago. Mensaje: `Medio de pago no válido: <motivo>`. No se crea el pedido |
| `503` | `servicio-productos` no tiene instancias, no responde o supera el timeout. Mensaje: `El servicio de productos no está disponible: <causa>`. No se crea el pedido |
| `503` | `servicio-pagos` no responde, supera los 2 s o devuelve un error gRPC. Mensaje: `El servicio de pagos no está disponible: <causa>`. No se crea el pedido |

#### Validación del medio de pago (gRPC)

`servicio-pedidos` llama a `pagos.v1.ValidacionPagos/ValidarMedioPago` ([contrato](../proto/pagos/v1/pagos.proto)) en `servicio-pagos:9090` (variable `PAGOS_GRPC_DIRECCION`), sin TLS y con un **deadline de 2 s**. Envía `medio_pago_id`, `monto_centavos` (el total en centavos) y el `correlation_id` del pedido. La llamada no cobra ni reserva fondos.

| Respuesta de `servicio-pagos` | HTTP | `message` |
|---|---|---|
| `valido = true` | sigue: `202` | |
| `MOTIVO_RECHAZO_MEDIO_PAGO_INEXISTENTE` | `422` | `Medio de pago no válido: el medio de pago no existe` |
| `MOTIVO_RECHAZO_MEDIO_PAGO_INACTIVO` | `422` | `Medio de pago no válido: el medio de pago está inactivo` |
| `MOTIVO_RECHAZO_MONTO_SUPERA_LIMITE` | `422` | `Medio de pago no válido: el monto supera el límite por operación` |
| `valido = false` sin motivo | `422` | `Medio de pago no válido: servicio-pagos no indicó el motivo` |
| Sin respuesta en 2 s (`DEADLINE_EXCEEDED`) | `503` | `El servicio de pagos no está disponible: sin respuesta en 2000 ms (timeout)` |
| Sin conexión (`UNAVAILABLE`) | `503` | `El servicio de pagos no está disponible: sin conexión` |
| Cualquier otro error gRPC | `503` | `El servicio de pagos no está disponible: respondió con el error gRPC <código>` |

- **Servicio apagado en Compose:** resolver el nombre de un contenedor que no existe o está detenido puede tardar más que el deadline, así que el `503` llega con cualquiera de los dos mensajes, `sin conexión` o `timeout`.
- **Nunca se asume éxito:** solo `valido = true` permite crear el pedido.
- **Sin reintentos propios:** el cliente HTTP decide si repite el `POST`. El Gateway no reintenta los `POST`.
- **Recuperación:** cuando `servicio-pagos` vuelve, la conexión se restablece sin reiniciar `servicio-pedidos`; la primera solicitud puede responder todavía `503`.
- La validación no garantiza el cobro: el saldo se comprueba al cobrar y, si no alcanza, la Saga compensa.

### Mensajería

El formato, la topología y las reglas de reintento están en el [diseño](diseno-eventos.md#4-mensajería). `servicio-pedidos` declara al arrancar la topología completa.

| Evento recibido en `pedidos.eventos` | Estado esperado | Estado nuevo | Comando que se emite |
|---|---|---|---|
| `inventario.evento.reservado` | `PENDIENTE` | `INVENTARIO_RESERVADO` | `pago.comando.procesar` |
| `inventario.evento.rechazado` | `PENDIENTE` | `RECHAZADO` | |
| `pago.evento.aprobado` | `INVENTARIO_RESERVADO` | `CONFIRMADO` | |
| `pago.evento.rechazado` | `INVENTARIO_RESERVADO` | `COMPENSANDO` | `inventario.comando.liberar` |
| `inventario.evento.liberado` | `COMPENSANDO` | `RECHAZADO` | |

- **Idempotencia:** cada `eventId` se registra en la misma transacción que aplica su efecto. Un evento repetido recibe ACK y no cambia nada.
- **Evento fuera de lugar** (el pedido no está en el estado esperado): se ignora con un aviso en el log y se confirma.
- **Fallo transitorio** (por ejemplo, la base no responde): hasta 3 reintentos por `pedidos.eventos.retry`, con la cabecera `x-intentos`, cada 5 s.
- **Mensaje mal formado, tipo desconocido, pedido inexistente o reintentos agotados:** va a `pedidos.eventos.dlq`.
- **Outbox:** cada segundo se publican los pendientes y se marcan como enviados solo cuando el broker los confirma.

Pendientes del outbox y mensajes ya procesados:

```bash
docker compose exec primary sh -c 'psql -U "$POSTGRES_USER" -d pedidos_db -c "SELECT id, tipo, correlation_id, creado_en, enviado_en FROM outbox ORDER BY id;"'
docker compose exec primary sh -c 'psql -U "$POSTGRES_USER" -d pedidos_db -c "SELECT event_id, tipo, procesado_en FROM mensaje_procesado ORDER BY procesado_en;"'
```

#### Publicar a mano los eventos de respuesta

Hace falta un pedido ya creado, y crearlo requiere que la validación del medio de pago responda. En la interfaz de administración (http://127.0.0.1:15672): **Exchanges → `saga.exchange` → Publish message**, con la routing key igual al tipo y un cuerpo como este (`pedidoId` es el id del pedido; use un `eventId` nuevo en cada evento y repítalo solo para probar duplicados):

```json
{
  "eventId": "11111111-1111-1111-1111-111111111111",
  "tipo": "inventario.evento.reservado",
  "fecha": "2026-12-02T15:00:00Z",
  "correlationId": "6f1a0d2e-8b0f-4a59-9a55-2f1f6f0c2a11",
  "datos": { "pedidoId": 1 }
}
```

- Éxito con `mp-demo-1`: ocurre automáticamente (`PENDIENTE` → `INVENTARIO_RESERVADO` → `CONFIRMADO`).
- Compensación con `mp-sin-saldo`: ocurre automáticamente (`PENDIENTE` → `INVENTARIO_RESERVADO` → `COMPENSANDO` → `RECHAZADO`, reponiendo el stock).
- Sin stock: ocurre automáticamente al crear un pedido por encima del stock disponible (`PENDIENTE` → `RECHAZADO`).
- Esta publicación manual sigue siendo útil para probar duplicados (reutilizando un `eventId`) o mensajes mal formados hacia la DLQ.

Con `mp-fallo-transitorio`, el cobro falla dos veces y el tercer intento se aprueba, tras dos esperas de 5 s. En el flujo normal, `servicio-productos` reserva y libera stock en `productos_db`, y `servicio-pagos` descuenta saldo en `pagos_db`; si se inyectan eventos a mano en el exchange, no ejecutan la lógica del participante suplantado.

### Timeouts y reintentos HTTP

La llamada a `servicio-productos` tiene timeout de conexión de 2 s y de lectura de 5 s (`productos.client.*` en `application.yml`).

- Si `GET /productos/{id}` falla por conexión o timeout, el LoadBalancer lo repite **una vez en otra instancia** (`spring.cloud.loadbalancer.retry.*`, con `spring-retry`). Así, mientras Eureka no expulsa una instancia caída (ver [arquitectura](arquitectura.md)), la consulta pasa a la instancia viva en lugar de responder `503`; solo tarda unos 2 s más. Repetir una consulta no tiene efectos secundarios.
- **Sin instancias disponibles** (las dos detenidas): el `GET` prueba las dos y responde `503`.

### Trazabilidad

Cada solicitud tiene un identificador. Si el cliente envía `X-Request-Id` (solo letras, números, `.`, `_` y `-`, hasta 64 caracteres) se conserva; si no, se genera un UUID. Se devuelve en la respuesta, aparece entre corchetes en cada línea de log y `servicio-pedidos` lo reenvía a `servicio-productos`.

Los mensajes usan además el `correlationId` del pedido y el `eventId` de cada mensaje, que aparecen en los logs al validar el medio de pago, crear el pedido, publicar y consumir. El `correlationId` viaja también en la solicitud gRPC, así que se puede seguir un pedido en los logs de `servicio-pagos`:

```
 INFO [3f2a...] [correlationId=6f1a...] ... PagosClient : Medio de pago validado por servicio-pagos: montoCentavos=149980
 INFO [3f2a...] [correlationId=6f1a...] ... SagaPedidos : Pedido 1 creado: productoId=1 cantidad=2 total=1499.80
 INFO [] [correlationId=6f1a... eventId=9b7c...] ... DespachadorOutbox : Outbox: publicado tipo=inventario.comando.reservar
```

```bash
docker compose logs servicio-pedidos | grep "correlationId=6f1a0d2e"
```

### Limitaciones de la Saga

- No tiene timeout: si un participante no responde, el pedido queda en un estado intermedio.
- La entrega es "al menos una vez": la protección contra duplicados la ponen los consumidores.
- No se garantiza el orden de los mensajes entre reintentos.
- El precio se toma al crear el pedido.

### Persistencia

`servicio-pedidos` usa su propia base, `pedidos_db`, con el rol `pedidos_app`, a través del módulo [`persistence-routing`](../persistence-routing/README.md): las escrituras (`@Transactional`) van al primario y las lecturas ordinarias (`@Transactional(readOnly = true)`: `GET /pedidos` y `GET /pedidos/{id}`) se reparten por turnos entre `replica1` y `replica2`. El consumidor y el despachador del outbox trabajan siempre en transacciones de escritura, así que usan el primario. La conexión se configura con `PERSISTENCE_ROUTING_*` en `docker-compose.yml`. Cada decisión queda en el log (`docker compose logs servicio-pedidos | grep "DB route"`); el despachador deja una línea cada segundo.

**Lectura ordinaria y lectura crítica de un pedido.** `GET /pedidos/{id}` tiene dos modos, que elige el cliente con el parámetro `consistencia`:

| Solicitud | Tipo | Nodo | Cuándo usarla |
|---|---|---|---|
| `GET /pedidos/{id}` (o `?consistencia=eventual`) | Ordinaria | Una réplica, por turnos | Consultas normales. Acepta consistencia eventual: un pedido creado hace un instante podría no verse todavía (`404` o estado anterior) |
| `GET /pedidos/{id}?consistencia=fuerte` | Crítica (`@ReadFromPrimary`) | El primario | Leer lo que acaba de cambiar, por ejemplo justo después de `POST /pedidos` |

Cualquier otro valor de `consistencia` responde `400`. La replicación es asíncrona y las réplicas se actualizan con un pequeño retraso (acotado por `max-lag`, 10 s), así que la lectura crítica es la que garantiza ver la escritura anterior. El log distingue las dos: `DB route=REPLICA node=replica1 tx=read-only` y `DB route=PRIMARY node=primary tx=read-only read=critical`.
