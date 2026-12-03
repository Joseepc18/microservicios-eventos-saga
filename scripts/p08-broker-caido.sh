#!/usr/bin/env bash
# P08 · Caída del broker (RabbitMQ) y recuperación mediante Transactional Outbox.
# Detiene solo rabbitmq, crea un pedido (debe responder 202 y dejar su comando pendiente en el
# outbox con enviado_en nulo), vuelve a iniciar rabbitmq y verifica que el pedido llega a
# CONFIRMADO sin reiniciar ningún servicio y sin efectos duplicados.
#
# Uso: scripts/p08-broker-caido.sh [cantidad]

. "$(dirname "$0")/lib/comun.sh"
CANTIDAD=${1:-2}
MEDIO_PAGO="${MEDIO_PAGO_ID:-mp-demo-1}"
iniciar_evidencia P08 "Caída del broker y recuperación con Transactional Outbox"

RMQ_DETENIDO=0
limpiar() {
    if [ "$RMQ_DETENIDO" -eq 1 ]; then
        echo "Restaurando rabbitmq tras salida anticipada..."
        dc start rabbitmq >/dev/null 2>&1 || true
    fi
    rm -rf "$TMP_DIR"
}
trap limpiar EXIT

fallos=0
verificar() {
    local desc=$1 obtenido=$2 esperado=$3
    if [ "$obtenido" = "$esperado" ]; then
        echo "[OK] $desc: $obtenido"
    else
        echo "[FALLO] $desc: esperado='$esperado', obtenido='$obtenido'"
        fallos=$((fallos + 1))
    fi
}

inicio_contenedor() {
    local cid
    cid=$(dc ps -q "$1" | tr -d '\r')
    docker inspect -f '{{.State.StartedAt}}' "$cid" | tr -d '\r'
}

titulo "1. Precondiciones y marcas de arranque de los servicios"
SERVICIOS_APP="api-gateway servicio-productos-1 servicio-productos-2 servicio-pedidos servicio-pagos"
for s in primary discovery-server $SERVICIOS_APP rabbitmq; do
    esperar_saludable "$s" 60
done
esperar_gateway 45

crear_producto p08
PRECIO_CENTAVOS=1000
MONTO_ESPERADO=$((PRECIO_CENTAVOS * CANTIDAD))
STOCK_ANTES=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id = $PRODUCTO_ID")
SALDO_ANTES=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id = '$MEDIO_PAGO'")

START_GW_ANTES=$(inicio_contenedor api-gateway)
START_PROD1_ANTES=$(inicio_contenedor servicio-productos-1)
START_PROD2_ANTES=$(inicio_contenedor servicio-productos-2)
START_PED_ANTES=$(inicio_contenedor servicio-pedidos)
START_PAG_ANTES=$(inicio_contenedor servicio-pagos)
echo "Estado inicial: productoId=$PRODUCTO_ID stock=$STOCK_ANTES | medio=$MEDIO_PAGO saldo_centavos=$SALDO_ANTES"
echo "StartedAt inicial: pedidos=$START_PED_ANTES | pagos=$START_PAG_ANTES"

titulo "2. Detener solo RabbitMQ (docker compose stop rabbitmq)"
echo "$(hora) docker compose stop rabbitmq"
RMQ_DETENIDO=1
dc stop rabbitmq
sleep 2
echo "\$ docker compose ps -a --format 'table {{.Service}}\t{{.Status}}'"
dc ps -a --format 'table {{.Service}}\t{{.Status}}'

ESTADO_RMQ=$(dc ps -a --format '{{.State}}' rabbitmq | tr -d '\r')
verificar "RabbitMQ detenido" "$ESTADO_RMQ" "exited"

r_health=$(http GET /actuator/health "p08-health-gateway")
echo "$(hora) GET /actuator/health (Gateway) -> $r_health"
verificar "Gateway saludable con RabbitMQ detenido" "${r_health%% *}" "200"

if dc exec -T servicio-pagos /app/servidor healthcheck >/dev/null 2>&1; then
    SALUD_PAGOS="SERVING"
else
    SALUD_PAGOS="NOT_SERVING"
fi
verificar "servicio-pagos gRPC saludable sin RabbitMQ" "$SALUD_PAGOS" "SERVING"

titulo "3. Crear pedido con RabbitMQ detenido"
r=$(http POST /api/pedidos "p08-crear-con-broker-caido" \
    '{"productoId":'"$PRODUCTO_ID"',"cantidad":'"$CANTIDAD"',"medioPagoId":"'"$MEDIO_PAGO"'"}')
HTTP_CODE="${r%% *}"
PEDIDO_ID=$(id_respuesta)
CORR_ID=$(campo_json_texto correlationId)
ESTADO_INICIAL=$(campo_json_texto estado)
echo "$(hora) POST /api/pedidos [p08-crear-con-broker-caido] -> $r"
[ -f "$CUERPO" ] && cat "$CUERPO"; echo
verificar "Código HTTP de POST /api/pedidos con broker caído" "$HTTP_CODE" "202"
verificar "Estado inicial con broker caído" "$ESTADO_INICIAL" "PENDIENTE"
[ -n "$PEDIDO_ID" ] && [ -n "$CORR_ID" ] || { echo "No se obtuvo pedidoId o correlationId"; exit 1; }

# Esperar más de un ciclo del despachador (1 s) para comprobar que el mensaje permanece pendiente.
sleep 3

titulo "4. Comprobar outbox pendiente (enviado_en IS NULL) y sin efectos prematuros"
sql primary pedidos_db "SELECT id, tipo, event_id, creado_en, enviado_en FROM outbox WHERE correlation_id = '$CORR_ID' ORDER BY id"
PENDIENTES_CAIDO=$(sql_valor primary pedidos_db "SELECT count(*) FROM outbox WHERE correlation_id = '$CORR_ID' AND enviado_en IS NULL")
TIPO_PENDIENTE=$(sql_valor primary pedidos_db "SELECT tipo FROM outbox WHERE correlation_id = '$CORR_ID' AND enviado_en IS NULL LIMIT 1")
RESERVAS_CAIDO=$(sql_valor primary productos_db "SELECT count(*) FROM reserva_inventario WHERE pedido_id = $PEDIDO_ID")
COBROS_CAIDO=$(sql_valor primary pagos_db "SELECT count(*) FROM cobro WHERE pedido_id = $PEDIDO_ID")

verificar "Filas pendientes en pedidos_db.outbox con broker caído" "$PENDIENTES_CAIDO" "1"
verificar "Tipo del comando pendiente en outbox" "$TIPO_PENDIENTE" "inventario.comando.reservar"
verificar "Reservas en productos_db mientras el broker está caído" "$RESERVAS_CAIDO" "0"
verificar "Cobros en pagos_db mientras el broker está caído" "$COBROS_CAIDO" "0"

titulo "5. Iniciar RabbitMQ (sin reiniciar ningún servicio) y esperar CONFIRMADO"
T_START=$(date -u +%s)
echo "$(hora) docker compose start rabbitmq"
dc start rabbitmq
RMQ_DETENIDO=0
esperar_saludable rabbitmq 60
esperar_estado_pedido "$PEDIDO_ID" "CONFIRMADO" 60
T_CONF=$(date -u +%s)
echo "$(hora) Pedido $PEDIDO_ID alcanzó CONFIRMADO $((T_CONF - T_START)) s después de iniciar rabbitmq"
cat "$CUERPO"; echo
ESTADO_FINAL=$(campo_json_texto estado)
verificar "Estado final tras recuperar RabbitMQ" "$ESTADO_FINAL" "CONFIRMADO"

titulo "6. Verificar que ningún servicio se reinició"
verificar "api-gateway sin reinicio" "$(inicio_contenedor api-gateway)" "$START_GW_ANTES"
verificar "servicio-productos-1 sin reinicio" "$(inicio_contenedor servicio-productos-1)" "$START_PROD1_ANTES"
verificar "servicio-productos-2 sin reinicio" "$(inicio_contenedor servicio-productos-2)" "$START_PROD2_ANTES"
verificar "servicio-pedidos sin reinicio" "$(inicio_contenedor servicio-pedidos)" "$START_PED_ANTES"
verificar "servicio-pagos sin reinicio" "$(inicio_contenedor servicio-pagos)" "$START_PAG_ANTES"

titulo "7. Comprobar outbox enviado, transiciones y ausencia de efectos duplicados"
sql primary pedidos_db "SELECT id, tipo, event_id, creado_en, enviado_en FROM outbox WHERE correlation_id = '$CORR_ID' ORDER BY id"
sql primary pedidos_db "SELECT id, pedido_id, estado_anterior, estado, motivo, fecha FROM pedido_transicion WHERE pedido_id = $PEDIDO_ID ORDER BY id"
sql primary pedidos_db "SELECT tipo, event_id, procesado_en FROM mensaje_procesado WHERE correlation_id = '$CORR_ID' ORDER BY procesado_en"
sql primary productos_db "SELECT id, pedido_id, producto_id, cantidad, estado FROM reserva_inventario WHERE pedido_id = $PEDIDO_ID"
sql primary pagos_db "SELECT id, pedido_id, medio_pago_id, monto_centavos, estado, motivo FROM cobro WHERE pedido_id = $PEDIDO_ID"

PENDIENTES_DESPUES=$(sql_valor primary pedidos_db "SELECT count(*) FROM outbox WHERE correlation_id = '$CORR_ID' AND enviado_en IS NULL")
ENVIADOS_PED=$(sql_valor primary pedidos_db "SELECT string_agg(tipo, '|' ORDER BY id) FROM outbox WHERE correlation_id = '$CORR_ID' AND enviado_en IS NOT NULL")
TRANSICIONES=$(sql_valor primary pedidos_db "SELECT string_agg(COALESCE(estado_anterior, '') || '->' || estado, '|' ORDER BY id) FROM pedido_transicion WHERE pedido_id = $PEDIDO_ID")
RESERVAS_FINAL=$(sql_valor primary productos_db "SELECT count(*) FROM reserva_inventario WHERE pedido_id = $PEDIDO_ID")
COBROS_FINAL=$(sql_valor primary pagos_db "SELECT count(*) FROM cobro WHERE pedido_id = $PEDIDO_ID")
STOCK_DESPUES=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id = $PRODUCTO_ID")
SALDO_DESPUES=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id = '$MEDIO_PAGO'")
PROC_PED=$(sql_valor primary pedidos_db "SELECT count(*) FROM mensaje_procesado WHERE correlation_id = '$CORR_ID'")
PROC_PROD=$(sql_valor primary productos_db "SELECT count(*) FROM mensaje_procesado WHERE correlation_id = '$CORR_ID'")
PROC_PAG=$(sql_valor primary pagos_db "SELECT count(*) FROM mensaje_procesado WHERE correlation_id = '$CORR_ID'")

verificar "Outbox sin pendientes tras recuperación" "$PENDIENTES_DESPUES" "0"
verificar "Comandos despachados en pedidos_db.outbox" "$ENVIADOS_PED" "inventario.comando.reservar|pago.comando.procesar"
verificar "Transiciones exactas sin duplicados" "$TRANSICIONES" "->PENDIENTE|PENDIENTE->INVENTARIO_RESERVADO|INVENTARIO_RESERVADO->CONFIRMADO"
verificar "Cantidad de reservas en productos_db" "$RESERVAS_FINAL" "1"
verificar "Stock descontado una sola vez" "$STOCK_DESPUES" "$((STOCK_ANTES - CANTIDAD))"
verificar "Cantidad de cobros en pagos_db" "$COBROS_FINAL" "1"
verificar "Saldo descontado una sola vez" "$SALDO_DESPUES" "$((SALDO_ANTES - MONTO_ESPERADO))"
verificar "Mensajes procesados en pedidos_db" "$PROC_PED" "2"
verificar "Mensajes procesados en productos_db" "$PROC_PROD" "1"
verificar "Mensajes procesados en pagos_db" "$PROC_PAG" "1"

titulo "8. Logs correlacionados por correlationId"
guardar_logs_saga "$CORR_ID"

titulo "Resultado"
echo "Esperado: con RabbitMQ detenido POST responde 202 y deja 1 fila en outbox con enviado_en nulo; al iniciar RabbitMQ llega a CONFIRMADO sin reiniciar servicios y sin duplicar reserva ni cobro."
echo "Obtenido: pedidoId=$PEDIDO_ID pendientes_caido=$PENDIENTES_CAIDO estado_final=$ESTADO_FINAL reservas=$RESERVAS_FINAL cobros=$COBROS_FINAL stock=$STOCK_ANTES->$STOCK_DESPUES saldo_centavos=$SALDO_ANTES->$SALDO_DESPUES fallos=$fallos"
if [ "$fallos" -eq 0 ]; then
    echo "Conclusión: P08 OK"
else
    echo "Conclusión: P08 FALLA ($fallos comprobaciones fallidas)"
    exit 1
fi
