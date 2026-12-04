#!/usr/bin/env bash
# P06 · Mensaje no procesable en la DLQ sin bloquear el resto.
# Publica un mensaje mal formado (JSON inválido) en saga.exchange con routing key
# inventario.comando.reservar, verifica que servicio-productos lo descarta de inmediato hacia
# inventario.comandos.dlq sin reintentar y luego ejecuta un pedido válido completo para comprobar
# que el flujo normal continúa hasta CONFIRMADO sin quedar bloqueado.
#
# Uso: scripts/p06-mensaje-dlq.sh [cantidad]

. "$(dirname "$0")/lib/comun.sh"
CANTIDAD=${1:-2}
MEDIO_PAGO="${MEDIO_PAGO_ID:-mp-demo-1}"
iniciar_evidencia P06 "Mensaje no procesable en la DLQ sin bloquear el resto"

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

titulo "1. Precondiciones y estado inicial de las colas"
for s in primary discovery-server api-gateway servicio-productos-1 servicio-productos-2 servicio-pedidos servicio-pagos rabbitmq; do
    esperar_saludable "$s" 60
done
esperar_gateway 45

crear_producto p06
PRECIO_CENTAVOS=1000
MONTO_ESPERADO=$((PRECIO_CENTAVOS * CANTIDAD))
STOCK_ANTES=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id = $PRODUCTO_ID")
SALDO_ANTES=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id = '$MEDIO_PAGO'")
rmq_mostrar_colas
DLQ_ANTES=$(rmq_cola_total inventario.comandos.dlq)
echo "Estado inicial: productoId=$PRODUCTO_ID stock=$STOCK_ANTES | saldo_centavos=$SALDO_ANTES | dlq_antes=$DLQ_ANTES"

titulo "2. Publicar mensaje mal formado en inventario.comandos"
MARCA="p06-$(date -u +%Y%m%d%H%M%S)"
PAYLOAD_MALO="{json-mal-formado-${MARCA}"
T_PUB=$(date -u +%s)
echo "$(hora) Publicando cuerpo mal formado: $PAYLOAD_MALO"
r_pub=$(rmq_publicar saga.exchange inventario.comando.reservar "$PAYLOAD_MALO")
echo "$(hora) Publish saga.exchange [inventario.comando.reservar] -> $r_pub $(cat "$RMQ_CUERPO")"
verificar "Publicación del mensaje mal formado (HTTP 200)" "${r_pub%% *}" "200"

# Esperar a que llegue a inventario.comandos.dlq (debe ocurrir de inmediato, sin pasar por retry).
i=0
DLQ_DESPUES=$DLQ_ANTES
while [ "$i" -lt 10 ]; do
    DLQ_DESPUES=$(rmq_cola_total inventario.comandos.dlq)
    [ "$DLQ_DESPUES" = "$((DLQ_ANTES + 1))" ] && break
    i=$((i + 1))
    sleep 1
done
T_DLQ=$(date -u +%s)
echo "$(hora) inventario.comandos.dlq pasó de $DLQ_ANTES a $DLQ_DESPUES en $((T_DLQ - T_PUB)) s"

titulo "3. Inspeccionar la DLQ y verificar ausencia de reintentos"
rmq_mostrar_colas
INV_READY=$(rmq_cola_ready inventario.comandos)
INV_RETRY=$(rmq_cola_total inventario.comandos.retry)

r_get=$(rmq_inspeccionar_cola inventario.comandos.dlq 10)
echo "$(hora) Inspección de inventario.comandos.dlq (ack_requeue_true) -> $r_get"
cat "$RMQ_CUERPO"; echo
TIENE_MARCA=$(grep -c "$MARCA" "$RMQ_CUERPO" || true)
TIENE_REJECTED=$(grep -c '"reason":"rejected"' "$RMQ_CUERPO" || true)

verificar "Mensaje descartado incrementó inventario.comandos.dlq en +1" "$DLQ_DESPUES" "$((DLQ_ANTES + 1))"
verificar "Cola principal inventario.comandos vacía tras descarte" "$INV_READY" "0"
verificar "Cola de reintentos inventario.comandos.retry sin mensajes" "$INV_RETRY" "0"
verificar "Payload mal formado presente en inventario.comandos.dlq" "$([ "$TIENE_MARCA" -ge 1 ] && echo si || echo no)" "si"
verificar "Cabecera x-death con reason=rejected en la DLQ" "$([ "$TIENE_REJECTED" -ge 1 ] && echo si || echo no)" "si"

titulo "4. Procesar un pedido válido posterior (sin bloqueo por la DLQ)"
r=$(http POST /api/pedidos "p06-pedido-valido" \
    '{"productoId":'"$PRODUCTO_ID"',"cantidad":'"$CANTIDAD"',"medioPagoId":"'"$MEDIO_PAGO"'"}')
HTTP_CODE="${r%% *}"
PEDIDO_ID=$(id_respuesta)
CORR_ID=$(campo_json_texto correlationId)
echo "$(hora) POST /api/pedidos [p06-pedido-valido] -> $r"
[ -f "$CUERPO" ] && cat "$CUERPO"; echo
verificar "Código HTTP del pedido válido posterior" "$HTTP_CODE" "202"
[ -n "$PEDIDO_ID" ] && [ -n "$CORR_ID" ] || { echo "No se obtuvo pedidoId o correlationId"; exit 1; }

esperar_estado_pedido "$PEDIDO_ID" "CONFIRMADO" 30
echo "$(hora) GET /api/pedidos/${PEDIDO_ID}?consistencia=fuerte -> 200"
cat "$CUERPO"; echo
ESTADO_FINAL=$(campo_json_texto estado)

sql primary pedidos_db "SELECT id, pedido_id, estado_anterior, estado, motivo, fecha FROM pedido_transicion WHERE pedido_id = $PEDIDO_ID ORDER BY id"
sql primary productos_db "SELECT id, pedido_id, producto_id, cantidad, estado FROM reserva_inventario WHERE pedido_id = $PEDIDO_ID"
sql primary pagos_db "SELECT id, pedido_id, medio_pago_id, monto_centavos, estado, motivo FROM cobro WHERE pedido_id = $PEDIDO_ID"

TRANSICIONES=$(sql_valor primary pedidos_db "SELECT string_agg(COALESCE(estado_anterior, '') || '->' || estado, '|' ORDER BY id) FROM pedido_transicion WHERE pedido_id = $PEDIDO_ID")
STOCK_DESPUES=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id = $PRODUCTO_ID")
RESERVA_ESTADO=$(sql_valor primary productos_db "SELECT estado || ':' || cantidad FROM reserva_inventario WHERE pedido_id = $PEDIDO_ID")
SALDO_DESPUES=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id = '$MEDIO_PAGO'")
COBRO_ESTADO=$(sql_valor primary pagos_db "SELECT estado || ':' || monto_centavos FROM cobro WHERE pedido_id = $PEDIDO_ID")
DLQ_FINAL=$(rmq_cola_total inventario.comandos.dlq)

verificar "Pedido válido posterior alcanzó CONFIRMADO" "$ESTADO_FINAL" "CONFIRMADO"
verificar "Transiciones del pedido posterior" "$TRANSICIONES" "->PENDIENTE|PENDIENTE->INVENTARIO_RESERVADO|INVENTARIO_RESERVADO->CONFIRMADO"
verificar "Stock descontado correctamente" "$STOCK_DESPUES" "$((STOCK_ANTES - CANTIDAD))"
verificar "Reserva creada correctamente" "$RESERVA_ESTADO" "RESERVADA:$CANTIDAD"
verificar "Saldo descontado correctamente" "$SALDO_DESPUES" "$((SALDO_ANTES - MONTO_ESPERADO))"
verificar "Cobro aprobado correctamente" "$COBRO_ESTADO" "APROBADO:$MONTO_ESPERADO"
verificar "Mensaje mal formado conservado en inventario.comandos.dlq" "$DLQ_FINAL" "$((DLQ_ANTES + 1))"

titulo "5. Logs del descarte a DLQ y del pedido válido posterior"
guardar_logs_saga "$CORR_ID"
{
    echo ""
    echo "=== Descarte a DLQ (desde $T0) ==="
    for s in servicio-productos-1 servicio-productos-2; do
        echo "--- $s ---"
        dc logs --no-log-prefix --since "$T0" "$s" 2>/dev/null \
            | grep -E 'Mensaje mal formado|va a la DLQ' || true
    done
} >> "$EVID/logs-saga.txt"
LOGS_DLQ=$(grep -c "Mensaje mal formado en inventario.comandos, va a la DLQ" "$EVID/logs-saga.txt" || true)
verificar "Log de descarte inmediato a DLQ en servicio-productos" "$([ "$LOGS_DLQ" -ge 1 ] && echo si || echo no)" "si"

titulo "Resultado"
echo "Esperado: el mensaje mal formado va directo a inventario.comandos.dlq sin pasar por retry, y un pedido válido posterior se completa normalmente hasta CONFIRMADO."
echo "Obtenido: dlq=$DLQ_ANTES->$DLQ_FINAL retry=$INV_RETRY pedidoPosterior=$PEDIDO_ID estado=$ESTADO_FINAL stock=$STOCK_ANTES->$STOCK_DESPUES saldo_centavos=$SALDO_ANTES->$SALDO_DESPUES fallos=$fallos"
if [ "$fallos" -eq 0 ]; then
    echo "Conclusión: P06 OK"
else
    echo "Conclusión: P06 FALLA ($fallos comprobaciones fallidas)"
    exit 1
fi
