# Utilidades de P05, P07, P09 y P10. Reutilizan el despliegue y las solicitudes de comun.sh.
GATEWAY_EXPLICITO=${GATEWAY:-}
. "$(dirname "${BASH_SOURCE[0]}")/comun.sh"
set -o pipefail

fallos=0
PRUEBA=""
FINALIZADA=0
PAGOS_DETENIDO=0
TRAZAS=""

verificar() {
    local descripcion=$1 obtenido=$2 esperado=$3
    if [ "$obtenido" = "$esperado" ]; then
        echo "[OK] $descripcion: $obtenido"
    else
        echo "[FALLO] $descripcion: esperado='$esperado', obtenido='$obtenido'"
        fallos=$((fallos + 1))
    fi
}

exigir() {
    verificar "$1" "$2" "$3"
    [ "$2" = "$3" ]
}

registrar_traza() { TRAZAS="$TRAZAS $1"; }

guardar_trazas() {
    local servicio patron
    local patrones=()
    for patron in $TRAZAS; do patrones+=(-e "$patron"); done
    : > "$EVID/logs-saga.txt"
    [ "${#patrones[@]}" -gt 0 ] || return 0
    for servicio in servicio-pedidos servicio-productos-1 servicio-productos-2 servicio-pagos; do
        echo "=== $servicio ===" >> "$EVID/logs-saga.txt"
        dc logs --no-log-prefix --since "$T0" "$servicio" 2>/dev/null \
            | grep -F "${patrones[@]}" | grep -v 'DB route=' >> "$EVID/logs-saga.txt" || true
    done
}

salir_prueba() {
    local codigo=$?
    trap - EXIT INT TERM
    if [ "$PAGOS_DETENIDO" -eq 1 ]; then
        echo "Restaurando servicio-pagos tras la salida de la prueba..."
        if dc start servicio-pagos && esperar_saludable servicio-pagos 90; then
            echo "servicio-pagos restaurado y healthy"
        else
            echo "[FALLO] No se pudo restaurar servicio-pagos; ejecutar docker compose start servicio-pagos"
            codigo=1
        fi
    fi
    if [ -n "$PRUEBA" ]; then
        guardar_trazas || codigo=1
        if [ "$FINALIZADA" -eq 0 ]; then
            echo
            echo "Esperado: $ESPERADO"
            echo "Obtenido: ejecución interrumpida antes de completar las comprobaciones (código $codigo)."
            echo "Conclusión: $PRUEBA FALLA; consultar salida.txt y logs-saga.txt."
            codigo=1
        fi
    fi
    # Solo se borra el archivo de respuesta conocido y luego el directorio vacío de mktemp.
    rm -f -- "$CUERPO"
    rmdir -- "$TMP_DIR" 2>/dev/null || true
    exit "$codigo"
}
trap salir_prueba EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

iniciar_prueba() {
    PRUEBA=$1
    ESPERADO=$3
    iniciar_evidencia "$1" "$2"
    RUN_ID="$(date -u +%s)-$$"
    echo "# Revisión: $(git rev-parse --short HEAD 2>/dev/null || echo desconocida)"
    echo "# Proyecto Compose: ${COMPOSE_PROJECT_NAME:-predeterminado}"
    echo "# Ejecución: $RUN_ID"
    # Descubre el puerto real, también en el despliegue aislado o con puertos de .env distintos.
    if [ -z "$GATEWAY_EXPLICITO" ]; then
        local publicado puerto
        publicado=$(dc port api-gateway 8080 | head -1 | tr -d '\r')
        puerto=${publicado##*:}
        [[ "$puerto" =~ ^[0-9]+$ ]] || { echo "No se encontró un puerto publicado del Gateway"; return 1; }
        GATEWAY="http://127.0.0.1:$puerto"
    fi
    echo "# Gateway: $GATEWAY"
}

cantidad_prueba() {
    CANTIDAD=${1:-2}
    [[ "$CANTIDAD" =~ ^[1-9][0-9]?$|^100$ ]] || { echo "La cantidad debe ser un entero de 1 a 100, sin ceros iniciales"; return 1; }
    MONTO_ESPERADO=$((1000 * CANTIDAD))
}

precondiciones_saga() {
    local servicio
    for servicio in primary replica1 replica2 discovery-server api-gateway servicio-productos-1 servicio-productos-2 servicio-pedidos servicio-pagos rabbitmq; do
        esperar_saludable "$servicio" 90
    done
    dc ps --format 'table {{.Service}}\t{{.Status}}'
    esperar_gateway 45
}

# Crea un medio propio de la prueba; no restablece ni modifica los medios de los usuarios.
crear_medio() {
    local sufijo=$1 activo=$2 limite=$3 saldo=$4 fallos_simulados=$5
    MEDIO_PAGO="mp-${PRUEBA,,}-$RUN_ID-$sufijo"
    sql primary pagos_db "INSERT INTO medio_pago (id, activo, limite_centavos, saldo_centavos, fallos_transitorios) VALUES ('$MEDIO_PAGO', $activo, $limite, $saldo, $fallos_simulados)"
}

solicitar_pedido() {
    local rid=$1 medio=$2 cantidad=$3
    registrar_traza "$rid"
    RESPUESTA=$(http POST /api/pedidos "$rid" '{"productoId":'"$PRODUCTO_ID"',"cantidad":'"$cantidad"',"medioPagoId":"'"$medio"'"}')
    CODIGO=${RESPUESTA%% *}
    echo "$(hora) POST /api/pedidos [$rid] -> $RESPUESTA"
    [ ! -f "$CUERPO" ] || { cat "$CUERPO"; echo; }
}

aceptar_pedido() {
    exigir "HTTP de creación" "$CODIGO" 202
    PEDIDO_ID=$(id_respuesta)
    CORR_ID=$(campo_json_texto correlationId)
    [[ "$PEDIDO_ID" =~ ^[0-9]+$ ]] && [[ "$CORR_ID" =~ ^[0-9a-f-]{36}$ ]] || return 1
    registrar_traza "$CORR_ID"
    verificar "Estado inicial de la Saga" "$(campo_json_texto estado)" PENDIENTE
}

esperar_valor() {
    local base=$1 consulta=$2 esperado=$3 limite=${4:-30} i=0 obtenido=""
    while [ "$i" -lt "$limite" ]; do
        obtenido=$(sql_valor primary "$base" "$consulta")
        [ "$obtenido" != "$esperado" ] || return 0
        i=$((i + 1))
        sleep 1
    done
    echo "[FALLO] Timeout esperando '$esperado' en $base; último valor: '$obtenido'"
    return 1
}

esperar_outboxes() {
    local base
    for base in pedidos_db productos_db pagos_db; do
        esperar_valor "$base" "SELECT count(*) FROM outbox WHERE correlation_id = '$1' AND enviado_en IS NULL" 0 30
    done
}

transiciones_pedido() {
    sql_valor primary pedidos_db "SELECT string_agg(COALESCE(estado_anterior, '') || '->' || estado, '|' ORDER BY id) FROM pedido_transicion WHERE pedido_id = $1"
}

tipos_outbox() {
    sql_valor primary "$1" "SELECT string_agg(tipo, '|' ORDER BY id) FROM outbox WHERE correlation_id = '$2' AND enviado_en IS NOT NULL"
}

log_cantidad() {
    local servicios=$1 identificador=$2 patron=$3
    # La lista de servicios es interna y permite buscar en las dos instancias de inventario.
    dc logs --no-log-prefix --since "$T0" $servicios 2>/dev/null \
        | grep -F "$identificador" | grep -E -c "$patron" || true
}

verificar_log() {
    local cantidad
    cantidad=$(log_cantidad "$2" "$3" "$4")
    verificar "$1" "$([ "${cantidad:-0}" -ge 1 ] && echo si || echo no)" si
}

correlacion_request() {
    local rid=$1 corr="" i=0
    while [ "$i" -lt 10 ]; do
        corr=$(dc logs --no-log-prefix --since "$T0" servicio-pedidos 2>/dev/null \
            | grep -F "[$rid]" | grep -o 'correlationId=[0-9a-f-]\{36\}' | head -1 | cut -d= -f2 || true)
        if [ -n "$corr" ]; then printf '%s\n' "$corr"; return 0; fi
        i=$((i + 1)); sleep 1
    done
    echo "No se encontró correlationId para $rid" >&2
    return 1
}

inicio_contenedor() {
    local id
    id=$(dc ps -q "$1" | tr -d '\r')
    [ -n "$id" ] || return 1
    docker inspect -f '{{.State.StartedAt}}' "$id" | tr -d '\r'
}

cola_mensajes() {
    dc exec -T rabbitmq rabbitmqctl -q list_queues name messages \
        | tr -d '\r' | awk -v cola="$1" '$1 == cola {print $2}'
}

sin_efectos_para_corr() {
    local corr=$1 base
    for base in pedidos_db productos_db pagos_db; do
        verificar "Sin outbox en $base para el rechazo" "$(sql_valor primary "$base" "SELECT count(*) FROM outbox WHERE correlation_id = '$corr'")" 0
        verificar "Sin mensajes procesados en $base para el rechazo" "$(sql_valor primary "$base" "SELECT count(*) FROM mensaje_procesado WHERE correlation_id = '$corr'")" 0
    done
    verificar "Sin pedido para el rechazo" "$(sql_valor primary pedidos_db "SELECT count(*) FROM pedido WHERE correlation_id = '$corr'")" 0
    verificar "Sin cobro para el rechazo" "$(sql_valor primary pagos_db "SELECT count(*) FROM cobro WHERE correlation_id = '$corr'")" 0
}

concluir_prueba() {
    titulo Resultado
    echo "Esperado: $ESPERADO"
    echo "Obtenido: $1; comprobaciones fallidas=$fallos."
    guardar_trazas
    echo "Logs correlacionados: $EVID/logs-saga.txt"
    FINALIZADA=1
    if [ "$fallos" -eq 0 ]; then
        echo "Conclusión: $PRUEBA OK. $2"
    else
        echo "Conclusión: $PRUEBA FALLA. Revisar las comprobaciones marcadas [FALLO]."
        return 1
    fi
}
