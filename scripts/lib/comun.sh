# Funciones comunes de los scripts de pruebas.
# Se carga con la ruta relativa desde el script hasta este archivo, por ejemplo desde scripts/:
#   . "$(dirname "$0")/lib/comun.sh"
#
# Variables opcionales:
#   ENV_FILE  archivo de variables para docker compose (por defecto, el .env de la raíz)
#   GATEWAY   URL base del Gateway (por defecto http://127.0.0.1:${GATEWAY_PORT:-8080})
#   EVIDENCIAS_DIR  carpeta de evidencias, relativa a la raíz (por defecto docs/evidencias)
#   MEDIO_PAGO_ID  medio de pago de los pedidos que crea crear_pedido (por defecto mp-demo-1)

set -eu

# Git Bash en Windows convierte argumentos que parecen rutas (/pedidos); se desactiva.
export MSYS_NO_PATHCONV=1

# La raíz se calcula desde este archivo, no desde el script que lo carga.
RAIZ=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
cd "$RAIZ"

GATEWAY="${GATEWAY:-http://127.0.0.1:${GATEWAY_PORT:-8080}}"
TMP_DIR=$(mktemp -d)
# Cuerpo de la última respuesta HTTP (http se ejecuta en un subshell; el archivo es compartido).
CUERPO="$TMP_DIR/cuerpo"
RMQ_CUERPO="$TMP_DIR/rmq_cuerpo"
# En Git Bash, curl puede ser el curl.exe de Windows, que no entiende rutas /tmp.
if command -v cygpath >/dev/null 2>&1; then
    CUERPO="$(cygpath -m "$TMP_DIR")/cuerpo"
    RMQ_CUERPO="$(cygpath -m "$TMP_DIR")/rmq_cuerpo"
fi
trap 'rm -rf "$TMP_DIR"' EXIT

dc() {
    if [ -n "${ENV_FILE:-}" ]; then
        docker compose --env-file "$ENV_FILE" "$@"
    else
        docker compose "$@"
    fi
}

# Envía la salida del script a la pantalla y a $EVIDENCIAS_DIR/<prueba>/salida.txt.
iniciar_evidencia() {
    EVID="${EVIDENCIAS_DIR:-docs/evidencias}/$1"
    mkdir -p "$EVID"
    exec > >(tee "$EVID/salida.txt") 2>&1
    echo "# $1 · $2"
    echo "# Ejecutado: $(date -u '+%Y-%m-%d %H:%M:%S') UTC"
    T0=$(ahora_utc)
}

ahora_utc() { date -u +%Y-%m-%dT%H:%M:%SZ; }
hora() { date -u +%H:%M:%S; }

titulo() { printf '\n## %s\n\n' "$*"; }

# Ejecuta SQL como administrador dentro del contenedor del nodo (primary, replica1, replica2),
# sin pedir la clave: el rol administrador usa la conexión local del contenedor.
sql() {
    local nodo=$1 base=$2 consulta=$3
    echo "\$ [$nodo/$base] $consulta"
    dc exec -T "$nodo" sh -c 'psql -U "$POSTGRES_USER" -d "$1" -X -P pager=off -c "$2"' sh "$base" "$consulta"
}

# Ejecuta una consulta SQL que devuelve un único valor escalar (sin encabezados ni formato).
sql_valor() {
    local nodo=$1 base=$2 consulta=$3
    dc exec -T "$nodo" sh -c 'psql -U "$POSTGRES_USER" -d "$1" -X -At -c "$2"' sh "$base" "$consulta" | tr -d '\r'
}

# Solicitud HTTP al Gateway con X-Request-Id. Imprime "código tiempo" y deja el cuerpo en el archivo $CUERPO.
# Uso: http GET /api/pedidos p05-lectura-1 [json]
http() {
    local metodo=$1 ruta=$2 rid=$3 datos=${4:-}
    # Sin respuesta, curl no escribe el archivo: se borra para no leer el cuerpo de la solicitud anterior.
    rm -f "$CUERPO"
    # Si falla la conexión, curl imprime igualmente "000 <tiempo>s".
    if [ -n "$datos" ]; then
        curl -s --connect-timeout "${HTTP_CONNECT_TIMEOUT:-3}" --max-time "${HTTP_TIMEOUT:-40}" -o "$CUERPO" -w '%{http_code} %{time_total}s' -X "$metodo" "$GATEWAY$ruta" \
            -H "X-Request-Id: $rid" -H 'Content-Type: application/json' -d "$datos" || true
    else
        curl -s --connect-timeout "${HTTP_CONNECT_TIMEOUT:-3}" --max-time "${HTTP_TIMEOUT:-40}" -o "$CUERPO" -w '%{http_code} %{time_total}s' -X "$metodo" "$GATEWAY$ruta" \
            -H "X-Request-Id: $rid" || true
    fi
}

# Primer valor de "id" del cuerpo JSON de la última respuesta.
id_respuesta() { grep -o '"id":[0-9]*' "$CUERPO" | head -1 | cut -d: -f2 | tr -d '\r'; }

# Extrae un campo JSON de texto simple (por ejemplo correlationId o estado) del último cuerpo.
campo_json_texto() {
    grep -o '"'"$1"'":"[^"]*"' "$CUERPO" | head -1 | sed 's/^"[^"]*":"//; s/"$//' | tr -d '\r'
}

# Nodo que atendió la solicitud, según el log "DB route" de servicio-pedidos.
nodo_de() {
    dc logs --no-log-prefix --since "$T0" servicio-pedidos 2>/dev/null \
        | grep "\[$1\]" | grep -o 'DB route=[A-Z]* node=[a-z0-9]* tx=[a-z-]*\( read=critical\)\?' | tail -1
}

# Guarda las líneas del enrutamiento (DB route/health/retry) de servicio-pedidos desde el inicio
# de la prueba en $EVIDENCIAS_DIR/<prueba>/logs-servicio-pedidos.txt.
guardar_logs() {
    dc logs --no-log-prefix --since "$T0" servicio-pedidos 2>/dev/null \
        | grep -E 'DB (route|health|retry)|Pedido [0-9]+ creado|Enrutamiento de persistencia' \
        > "$EVID/logs-servicio-pedidos.txt" || true
    echo "Logs de enrutamiento guardados en $EVID/logs-servicio-pedidos.txt ($(wc -l < "$EVID/logs-servicio-pedidos.txt") líneas)"
}

estado_contenedores() {
    echo "\$ docker compose ps -a primary replica1 replica2 servicio-pedidos"
    dc ps -a --format 'table {{.Service}}\t{{.Status}}' primary replica1 replica2 servicio-pedidos
}

# Crea un producto con stock suficiente para las pruebas y deja su id en $PRODUCTO_ID.
crear_producto() {
    local r
    r=$(http POST /api/productos "$1-producto" \
        '{"nombre":"Producto de prueba '"$1"'","descripcion":"Creado por el script de la prueba '"$1"'","precio":10.00,"stock":100000}')
    PRODUCTO_ID=$(id_respuesta)
    echo "POST /api/productos -> $r, productoId=$PRODUCTO_ID"
    [ "${r%% *}" = 201 ] || { echo "No se pudo crear el producto de prueba"; exit 1; }
}

# Crea un pedido y deja su id en $PEDIDO_ID. Uso: crear_pedido <request-id>
# El pedido se acepta (202) en estado PENDIENTE: la Saga continúa por mensajería.
crear_pedido() {
    local r medio=${MEDIO_PAGO_ID:-mp-demo-1}
    r=$(http POST /api/pedidos "$1" '{"productoId":'"$PRODUCTO_ID"',"cantidad":1,"medioPagoId":"'"$medio"'"}')
    PEDIDO_ID=$(id_respuesta)
    echo "$(hora) POST /api/pedidos [$1] -> $r, pedidoId=$PEDIDO_ID"
    [ "${r%% *}" = 202 ] && [ -n "$PEDIDO_ID" ] || { echo "No se pudo crear el pedido $1"; exit 1; }
}

esperar_saludable() {
    local servicio=$1 limite=${2:-120} i=0
    while [ "$(dc ps --format '{{.Health}}' "$servicio" | tr -d '\r')" != healthy ]; do
        i=$((i + 1))
        [ "$i" -le "$limite" ] || { echo "$servicio no quedó healthy"; return 1; }
        sleep 1
    done
}

# Espera hasta que el Gateway responda 200 en productos y pedidos (útil tras un arranque en frío).
esperar_gateway() {
    local limite=${1:-90} i=0 r1 r2
    while [ "$i" -lt "$limite" ]; do
        r1=$(http GET /api/productos "espera-prod-$i")
        r2=$(http GET /api/pedidos "espera-ped-$i")
        if [ "${r1%% *}" = 200 ] && [ "${r2%% *}" = 200 ]; then
            return 0
        fi
        i=$((i + 1))
        sleep 2
    done
    echo "El Gateway no respondió 200 en /api/productos y /api/pedidos tras $((limite * 2)) s"
    return 1
}

# Consulta GET /api/pedidos/{id}?consistencia=fuerte cada segundo hasta alcanzar el estado esperado.
esperar_estado_pedido() {
    local pedido_id=$1 esperado=$2 limite=${3:-30} i=0 r estado=""
    while [ "$i" -lt "$limite" ]; do
        i=$((i + 1))
        r=$(http GET "/api/pedidos/${pedido_id}?consistencia=fuerte" "espera-pedido-${pedido_id}-${i}")
        if [ "${r%% *}" = 200 ]; then
            estado=$(campo_json_texto estado)
            if [ "$estado" = "$esperado" ]; then
                return 0
            fi
            if [ "$estado" = "CONFIRMADO" ] || [ "$estado" = "RECHAZADO" ]; then
                echo "El pedido $pedido_id terminó en estado final $estado (se esperaba $esperado)"
                return 1
            fi
        fi
        sleep 1
    done
    echo "El pedido $pedido_id no alcanzó el estado $esperado en $limite s (último estado: ${estado:-desconocido})"
    return 1
}

# Guarda en $EVID/logs-saga.txt las líneas de logs correlacionadas por correlationId en los tres
# servicios de negocio, excluyendo las líneas periódicas de enrutamiento (DB route).
guardar_logs_saga() {
    local corr=$1 archivo="$EVID/logs-saga.txt" s
    : > "$archivo"
    for s in servicio-pedidos servicio-productos-1 servicio-productos-2 servicio-pagos; do
        echo "=== $s ===" >> "$archivo"
        dc logs --no-log-prefix "$s" 2>/dev/null \
            | grep -F "$corr" | grep -v 'DB route=' >> "$archivo" || true
    done
    echo "Logs de la Saga guardados en $archivo ($(wc -l < "$archivo" | tr -d ' ') líneas)"
}

# Lee una variable desde el entorno o, si no está exportada, desde ${ENV_FILE:-.env}.
cargar_var_env() {
    local nombre=$1 defecto=${2:-} archivo="${ENV_FILE:-.env}" valor=""
    eval "valor=\${$nombre:-}"
    if [ -n "$valor" ]; then
        printf '%s' "$valor"
        return 0
    fi
    if [ -f "$archivo" ]; then
        valor=$(grep -E "^[[:space:]]*${nombre}=" "$archivo" | tail -1 | cut -d= -f2- | tr -d '\r')
    fi
    printf '%s' "${valor:-$defecto}"
}

# Devuelve "messages_ready messages_unacknowledged messages consumers" de una cola RabbitMQ.
rmq_cola_stats() {
    local cola=$1 linea
    linea=$(dc exec -T rabbitmq rabbitmqctl list_queues --no-table-headers --silent \
        name messages_ready messages_unacknowledged messages consumers 2>/dev/null \
        | tr -d '\r' | awk -v q="$cola" '$1 == q {print $2, $3, $4, $5}')
    if [ -n "$linea" ]; then
        printf '%s' "$linea"
    else
        printf '0 0 0 0'
    fi
}

rmq_cola_ready() {
    rmq_cola_stats "$1" | awk '{print $1}'
}

rmq_cola_total() {
    rmq_cola_stats "$1" | awk '{print $3}'
}

rmq_cola_consumidores() {
    rmq_cola_stats "$1" | awk '{print $4}'
}

rmq_mostrar_colas() {
    echo "\$ rabbitmqctl list_queues name messages_ready messages_unacknowledged messages consumers"
    dc exec -T rabbitmq rabbitmqctl list_queues --silent \
        name messages_ready messages_unacknowledged messages consumers | tr -d '\r'
}

# Invoca la API HTTP de administración de RabbitMQ y deja el cuerpo en $RMQ_CUERPO.
rmq_api() {
    local metodo=$1 ruta=$2 datos=${3:-} usuario clave puerto url
    usuario=$(cargar_var_env RABBITMQ_USER saga)
    clave=$(cargar_var_env RABBITMQ_PASSWORD "")
    puerto=$(cargar_var_env RABBITMQ_UI_PORT 15672)
    url="http://127.0.0.1:${puerto}/api${ruta}"
    rm -f "$RMQ_CUERPO"
    if [ -n "$datos" ]; then
        curl -s -u "${usuario}:${clave}" -o "$RMQ_CUERPO" -w '%{http_code} %{time_total}s' \
            -X "$metodo" "$url" -H 'Content-Type: application/json' -d "$datos" || true
    else
        curl -s -u "${usuario}:${clave}" -o "$RMQ_CUERPO" -w '%{http_code} %{time_total}s' \
            -X "$metodo" "$url" || true
    fi
}

# Publica un mensaje persistente en un exchange de RabbitMQ usando payload en base64 para
# preservar intacto cualquier JSON (incluidos cuerpos mal formados).
rmq_publicar() {
    local exchange=$1 routing_key=$2 payload=$3 message_id=${4:-} b64 props cuerpo r
    b64=$(printf '%s' "$payload" | base64 | tr -d '\r\n')
    if [ -n "$message_id" ]; then
        props='"content_type":"application/json","delivery_mode":2,"message_id":"'"$message_id"'"'
    else
        props='"content_type":"application/json","delivery_mode":2'
    fi
    cuerpo='{"properties":{'"$props"'},"routing_key":"'"$routing_key"'","payload":"'"$b64"'","payload_encoding":"base64"}'
    r=$(rmq_api POST "/exchanges/%2F/${exchange}/publish" "$cuerpo")
    echo "$r"
}

# Inspecciona mensajes de una cola sin consumirlos (ack_requeue_true).
rmq_inspeccionar_cola() {
    local cola=$1 cantidad=${2:-5}
    rmq_api POST "/queues/%2F/${cola}/get" \
        '{"count":'"$cantidad"',"ackmode":"ack_requeue_true","encoding":"auto"}'
}

# Espera hasta que una cola tenga exactamente el número indicado de consumidores.
esperar_consumidores_cola() {
    local cola=$1 esperado=$2 limite=${3:-45} i=0 actual=0
    while [ "$i" -lt "$limite" ]; do
        actual=$(rmq_cola_consumidores "$cola")
        if [ "$actual" = "$esperado" ]; then
            return 0
        fi
        i=$((i + 1))
        sleep 1
    done
    echo "La cola $cola no alcanzó $esperado consumidores en $limite s (actual: $actual)"
    return 1
}

# Espera hasta que Eureka reporte las dos instancias de servicio-productos en estado UP.
esperar_productos_en_eureka() {
    local esperado=${1:-2} limite=${2:-45} i=0 eureka_port url n
    eureka_port=$(cargar_var_env EUREKA_PORT 8761)
    url="http://127.0.0.1:${eureka_port}/eureka/apps/SERVICIO-PRODUCTOS"
    while [ "$i" -lt "$limite" ]; do
        n=$(curl -s -H "Accept: application/json" "$url" 2>/dev/null \
            | grep -o '"status":"UP"' | wc -l | tr -d ' \r')
        if [ "${n:-0}" -ge "$esperado" ]; then
            return 0
        fi
        i=$((i + 1))
        sleep 2
    done
    echo "Eureka no registró $esperado instancias UP de SERVICIO-PRODUCTOS tras $((limite * 2)) s (vistas: ${n:-0})"
    return 1
}

# Recrea ambas instancias de servicio-productos con el consumidor AMQP encendido (true) o apagado (false).
configurar_consumidor_productos() {
    local activo=$1 consumidores_esperados
    if [ "$activo" = "true" ]; then
        consumidores_esperados=2
    else
        consumidores_esperados=0
    fi
    SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP="$activo" \
        dc up -d --no-deps --force-recreate servicio-productos-1 servicio-productos-2
    esperar_saludable servicio-productos-1 90
    esperar_saludable servicio-productos-2 90
    esperar_productos_en_eureka 2 45
    esperar_consumidores_cola inventario.comandos "$consumidores_esperados" 45
    # Un ciclo de refresco de Eureka (5 s) para que Gateway y servicio-pedidos vean las instancias nuevas.
    sleep 6
    esperar_gateway 30
}
