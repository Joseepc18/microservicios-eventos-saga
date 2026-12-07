# Colección de solicitudes

Ejemplos reproducibles de todas las operaciones de `servicio-productos` y `servicio-pedidos`, siempre **a través del Gateway** (`/api/...`), más solicitudes de verificación y de error. Las operaciones, cuerpos y códigos de respuesta están descritos en [docs/api.md](../docs/api.md).

| Archivo | Contenido |
|---|---|
| [verificacion.http](verificacion.http) | Salud del Gateway y de los servicios, rutas `lb://`, registro de Eureka y la solicitud para comprobar el balanceo |
| [productos.http](productos.http) | CRUD de productos |
| [pedidos.http](pedidos.http) | Crear, consultar y listar pedidos; `X-Request-Id` |
| [errores.http](errores.http) | `404`, `422`, `400`, `405` y `415` de ambos servicios |
| [servicio-caido.http](servicio-caido.http) | `503` con `servicio-productos` o `servicio-pagos` detenido (requiere detener contenedores) |

## Cómo usarla

1. Levantar el sistema (ver el [README principal](../README.md)):

   ```bash
   cp .env.example .env
   docker compose up -d --build --wait
   ```

2. Abrir los archivos `.http` con **VS Code** y la extensión [REST Client](https://marketplace.visualstudio.com/items?itemName=humao.rest-client) (se envía cada solicitud con *Send Request*). También se pueden abrir con el cliente HTTP de IntelliJ IDEA.

3. Ejecutar cada archivo **de arriba hacia abajo**: algunas solicitudes usan el resultado de una anterior del mismo archivo (por ejemplo, `productos.http` elimina el producto que creó antes).

Las variables (`@gateway`, `@eureka`, etc.) están al inicio de cada archivo. Si cambiaste un puerto en `.env`, edítalo ahí. Se usa `127.0.0.1` y no `localhost` porque en Windows con Docker Desktop `localhost` puede resolver primero a IPv6 y la solicitud se queda colgada.

Cada solicitud indica en un comentario el código que debe devolver (`# Esperado: 201`).

## Notas

- **Compatibilidad:** las referencias a respuestas anteriores (`{{crearProducto.response.body.$.id}}`) usan la sintaxis de REST Client. IntelliJ no las entiende: allí hay que reemplazar el identificador a mano por el que devolvió la solicitud anterior.
- **`X-Instance-Id`:** la respuesta indica qué instancia atendió la solicitud (`productos-1`, `productos-2` o `pedidos-1`). Repetir `GET /api/productos/1` en `verificacion.http` muestra el balanceo.
- **Flujo completo de pedidos:** al crear un pedido (`POST /api/pedidos`), `servicio-pedidos` valida el medio de pago por gRPC contra `servicio-pagos` (`422` si no sirve, `503` si no responde) y la Saga ejecuta automáticamente la reserva en `servicio-productos` y el cobro (o compensación) en `servicio-pagos`. Los medios de pago de ejemplo cargados por `servicio-pagos` son `mp-demo-1`, `mp-inactivo`, `mp-sin-saldo` y `mp-fallo-transitorio`. Para volver a los datos iniciales: `docker compose down -v` y levantar de nuevo.
- **Servicio caído:** seguir los pasos de [servicio-caido.http](servicio-caido.http): detener las dos instancias de productos (esperar ~30 s) o detener `servicio-pagos`, enviar las solicitudes y volver a iniciarlos con `docker compose start`.
- **Sin secretos:** la colección no contiene claves ni tokens. Las contraseñas de la base de datos y de RabbitMQ solo existen en el archivo `.env`, que no se versiona.

## Verificación por línea de comandos (gRPC y RabbitMQ)

Los archivos `.http` cubren las solicitudes REST a través del Gateway. Para comprobar además la comunicación gRPC y el estado del broker RabbitMQ desde la raíz del repositorio:

### RabbitMQ (colas, consumidores y DLQ)

```bash
# Ver las 9 colas de la Saga, mensajes listos, sin confirmar y consumidores activos
docker compose exec -T rabbitmq rabbitmqctl list_queues name messages_ready messages_unacknowledged consumers

# Ver los exchanges y bindings declarados (saga.exchange y saga.dlx)
docker compose exec -T rabbitmq rabbitmqctl list_exchanges name type durable
docker compose exec -T rabbitmq rabbitmqctl list_bindings source_name destination_name routing_key
```

En un entorno sano, `inventario.comandos` figura con `2` consumidores (`servicio-productos-1` y `servicio-productos-2`), `pedidos.eventos` con `1`, `pagos.comandos` con `1`, y las colas `.retry` y `.dlq` con `0` mensajes. Para inspeccionar el contenido y la cabecera `x-death` de un mensaje en la DLQ sin eliminarlo, abrir http://127.0.0.1:15672 con `RABBITMQ_USER` y `RABBITMQ_PASSWORD` del `.env` (*Queues and Streams* → `<cola>.dlq` → *Get messages* con `Nack message requeue true`).

Para pausar y reactivar solo el consumidor de inventario en `servicio-productos` (sin detener su API REST):

```bash
SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=false docker compose up -d --no-deps --force-recreate servicio-productos-1 servicio-productos-2
SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=true docker compose up -d --no-deps --force-recreate servicio-productos-1 servicio-productos-2
```

### gRPC (`servicio-pagos`)

```bash
# Salud del servidor gRPC
docker compose exec -T servicio-pagos /app/servidor healthcheck

# Validación de medio de pago (otros casos y medios de prueba en servicio-pagos/README.md)
docker compose exec -T servicio-pagos /app/servidor validar --medio mp-demo-1 --monto 1250
```
