#!/usr/bin/env bash
# P04 · Mensaje duplicado con el mismo eventId sin duplicar el efecto.
# Completa un pedido normal hasta CONFIRMADO, toma los mensajes reales emitidos en el outbox
# (inventario.comando.reservar, inventario.evento.reservado y pago.comando.procesar), los republica
# en RabbitMQ conservando exactamente el mismo eventId y verifica que los tres servicios los
# confirman (ACK) sin repetir descuentos de stock, reservas, cobros, saldo ni transiciones.
#
# Uso: scripts/p04-duplicado-event-id.sh [cantidad]

. "$(dirname "$0")/lib/comun.sh"
CANTIDAD=${1:-2}
MEDIO_PAGO="${MEDIO_PAGO_ID:-mp-demo-1}"
iniciar_evidencia P04 "Reenvío del mismo eventId sin duplicar el efecto"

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

titulo "1. Precondiciones y estado inicial"
for s in primary discovery-server api-gateway servicio-productos-1 servicio-productos-2 servicio-pedidos servicio-pagos rabbitmq; do
    esperar_saludable "$s" 60
done
esperar_gateway 45

crear_producto p04
PRECIO_CENTAVOS=1000
MONTO_ESPERADO=$((PRECIO_CENTAVOS * CANTIDAD))
STOCK_ANTES=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id = $PRODUCTO_ID")
SALDO_ANTES=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id = '$MEDIO_PAGO'")
DLQ_INV_ANTES=$(rmq_cola_total inventario.comandos.dlq)
DLQ_PED_ANTES=$(rmq_cola_total pedidos.eventos.dlq)
DLQ_PAG_ANTES=$(rmq_cola_total pagos.comandos.dlq)
echo "Estado inicial: productoId=$PRODUCTO_ID stock=$STOCK_ANTES | medio=$MEDIO_PAGO saldo_centavos=$SALDO_ANTES"

titulo "2. Completar un pedido normal (referencia antes del duplicado)"
r=$(http POST /api/pedidos "p04-crear-pedido" \
    '{"productoId":'"$PRODUCTO_ID"',"cantidad":'"$CANTIDAD"',"medioPagoId":"'"$MEDIO_PAGO"'"}')
HTTP_CODE="${r%% *}"
PEDIDO_ID=$(id_respuesta)
CORR_ID=$(campo_json_texto correlationId)
echo "$(hora) POST /api/pedidos [p04-crear-pedido] -> $r"
[ -f "$CUERPO" ] && cat "$CUERPO"; echo
verificar "Código HTTP de POST /api/pedidos" "$HTTP_CODE" "202"
[ -n "$PEDIDO_ID" ] && [ -n "$CORR_ID" ] || { echo "No se obtuvo pedidoId o correlationId"; exit 1; }

esperar_estado_pedido "$PEDIDO_ID" "CONFIRMADO" 30
STOCK_TRAS_PEDIDO=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id = $PRODUCTO_ID")
SALDO_TRAS_PEDIDO=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id = '$MEDIO_PAGO'")
verificar "Stock tras pedido inicial" "$STOCK_TRAS_PEDIDO" "$((STOCK_ANTES - CANTIDAD))"
verificar "Saldo tras pedido inicial" "$SALDO_TRAS_PEDIDO" "$((SALDO_ANTES - MONTO_ESPERADO))"

titulo "3. Obtener los sobres originales del outbox y republicarlos con el mismo eventId"
EVENT_ID_INV=$(sql_valor primary pedidos_db "SELECT event_id FROM outbox WHERE correlation_id = '$CORR_ID' AND tipo = 'inventario.comando.reservar' LIMIT 1")
CUERPO_INV=$(sql_valor primary pedidos_db "SELECT cuerpo FROM outbox WHERE correlation_id = '$CORR_ID' AND tipo = 'inventario.comando.reservar' LIMIT 1")

EVENT_ID_EVT=$(sql_valor primary productos_db "SELECT event_id FROM outbox WHERE correlation_id = '$CORR_ID' AND tipo = 'inventario.evento.reservado' LIMIT 1")
CUERPO_EVT=$(sql_valor primary productos_db "SELECT cuerpo FROM outbox WHERE correlation_id = '$CORR_ID' AND tipo = 'inventario.evento.reservado' LIMIT 1")

EVENT_ID_PAG=$(sql_valor primary pedidos_db "SELECT event_id FROM outbox WHERE correlation_id = '$CORR_ID' AND tipo = 'pago.comando.procesar' LIMIT 1")
CUERPO_PAG=$(sql_valor primary pedidos_db "SELECT cuerpo FROM outbox WHERE correlation_id = '$CORR_ID' AND tipo = 'pago.comando.procesar' LIMIT 1")

echo "Republicando inventario.comando.reservar (eventId=$EVENT_ID_INV)"
r_pub_inv=$(rmq_publicar saga.exchange inventario.comando.reservar "$CUERPO_INV" "$EVENT_ID_INV")
echo "$(hora) Publish inventario.comando.reservar -> $r_pub_inv $(cat "$RMQ_CUERPO")"

echo "Republicando inventario.evento.reservado (eventId=$EVENT_ID_EVT)"
r_pub_evt=$(rmq_publicar saga.exchange inventario.evento.reservado "$CUERPO_EVT" "$EVENT_ID_EVT")
echo "$(hora) Publish inventario.evento.reservado -> $r_pub_evt $(cat "$RMQ_CUERPO")"

echo "Republicando pago.comando.procesar (eventId=$EVENT_ID_PAG)"
r_pub_pag=$(rmq_publicar saga.exchange pago.comando.procesar "$CUERPO_PAG" "$EVENT_ID_PAG")
echo "$(hora) Publish pago.comando.procesar -> $r_pub_pag $(cat "$RMQ_CUERPO")"

verificar "Publicación duplicado inventario.comando.reservar (HTTP 200)" "${r_pub_inv%% *}" "200"
verificar "Publicación duplicado inventario.evento.reservado (HTTP 200)" "${r_pub_evt%% *}" "200"
verificar "Publicación duplicado pago.comando.procesar (HTTP 200)" "${r_pub_pag%% *}" "200"

# Esperar el consumo de los tres mensajes duplicados.
sleep 4

titulo "4. Comprobar que no se duplicó ningún efecto ni hubo reintentos o DLQ"
rmq_mostrar_colas

sql primary pedidos_db "SELECT id, pedido_id, estado_anterior, estado, motivo, fecha FROM pedido_transicion WHERE pedido_id = $PEDIDO_ID ORDER BY id"
sql primary pedidos_db "SELECT id, tipo, event_id, (enviado_en IS NOT NULL) AS enviado FROM outbox WHERE correlation_id = '$CORR_ID' ORDER BY id"
sql primary pedidos_db "SELECT tipo, event_id, procesado_en FROM mensaje_procesado WHERE correlation_id = '$CORR_ID' ORDER BY procesado_en"
sql primary productos_db "SELECT id, pedido_id, producto_id, cantidad, estado FROM reserva_inventario WHERE pedido_id = $PEDIDO_ID"
sql primary productos_db "SELECT id, tipo, event_id, (enviado_en IS NOT NULL) AS enviado FROM outbox WHERE correlation_id = '$CORR_ID' ORDER BY id"
sql primary productos_db "SELECT tipo, event_id, procesado_en FROM mensaje_procesado WHERE correlation_id = '$CORR_ID' ORDER BY procesado_en"
sql primary pagos_db "SELECT id, pedido_id, medio_pago_id, monto_centavos, estado, motivo FROM cobro WHERE pedido_id = $PEDIDO_ID"
sql primary pagos_db "SELECT id, tipo, event_id, (enviado_en IS NOT NULL) AS enviado FROM outbox WHERE correlation_id = '$CORR_ID' ORDER BY id"
sql primary pagos_db "SELECT tipo, event_id, procesado_en FROM mensaje_procesado WHERE correlation_id = '$CORR_ID' ORDER BY procesado_en"

STOCK_DESPUES=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id = $PRODUCTO_ID")
RESERVAS_FINAL=$(sql_valor primary productos_db "SELECT count(*) FROM reserva_inventario WHERE pedido_id = $PEDIDO_ID")
SALDO_DESPUES=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id = '$MEDIO_PAGO'")
COBROS_FINAL=$(sql_valor primary pagos_db "SELECT count(*) FROM cobro WHERE pedido_id = $PEDIDO_ID")
TRANSICIONES=$(sql_valor primary pedidos_db "SELECT string_agg(COALESCE(estado_anterior, '') || '->' || estado, '|' ORDER BY id) FROM pedido_transicion WHERE pedido_id = $PEDIDO_ID")
OUTBOX_PED=$(sql_valor primary pedidos_db "SELECT count(*) FROM outbox WHERE correlation_id = '$CORR_ID'")
OUTBOX_PROD=$(sql_valor primary productos_db "SELECT count(*) FROM outbox WHERE correlation_id = '$CORR_ID'")
OUTBOX_PAG=$(sql_valor primary pagos_db "SELECT count(*) FROM outbox WHERE correlation_id = '$CORR_ID'")
PROC_PED=$(sql_valor primary pedidos_db "SELECT count(*) FROM mensaje_procesado WHERE correlation_id = '$CORR_ID'")
PROC_PROD=$(sql_valor primary productos_db "SELECT count(*) FROM mensaje_procesado WHERE correlation_id = '$CORR_ID'")
PROC_PAG=$(sql_valor primary pagos_db "SELECT count(*) FROM mensaje_procesado WHERE correlation_id = '$CORR_ID'")

DLQ_INV_DESPUES=$(rmq_cola_total inventario.comandos.dlq)
DLQ_PED_DESPUES=$(rmq_cola_total pedidos.eventos.dlq)
DLQ_PAG_DESPUES=$(rmq_cola_total pagos.comandos.dlq)

verificar "Stock sin segundo descuento tras duplicado" "$STOCK_DESPUES" "$STOCK_TRAS_PEDIDO"
verificar "Una sola reserva en productos_db" "$RESERVAS_FINAL" "1"
verificar "Saldo sin segundo descuento tras duplicado" "$SALDO_DESPUES" "$SALDO_TRAS_PEDIDO"
verificar "Un solo cobro en pagos_db" "$COBROS_FINAL" "1"
verificar "Transiciones intactas en pedidos_db" "$TRANSICIONES" "->PENDIENTE|PENDIENTE->INVENTARIO_RESERVADO|INVENTARIO_RESERVADO->CONFIRMADO"
verificar "Filas en pedidos_db.outbox sin duplicar" "$OUTBOX_PED" "2"
verificar "Filas en productos_db.outbox sin duplicar" "$OUTBOX_PROD" "1"
verificar "Filas en pagos_db.outbox sin duplicar" "$OUTBOX_PAG" "1"
verificar "Filas en pedidos_db.mensaje_procesado sin duplicar" "$PROC_PED" "2"
verificar "Filas en productos_db.mensaje_procesado sin duplicar" "$PROC_PROD" "1"
verificar "Filas en pagos_db.mensaje_procesado sin duplicar" "$PROC_PAG" "1"
verificar "Sin mensajes nuevos en inventario.comandos.dlq" "$DLQ_INV_DESPUES" "$DLQ_INV_ANTES"
verificar "Sin mensajes nuevos en pedidos.eventos.dlq" "$DLQ_PED_DESPUES" "$DLQ_PED_ANTES"
verificar "Sin mensajes nuevos en pagos.comandos.dlq" "$DLQ_PAG_DESPUES" "$DLQ_PAG_ANTES"

titulo "5. Logs correlacionados por correlationId"
guardar_logs_saga "$CORR_ID"
DUP_PROD=$(grep -c "Mensaje duplicado tipo=inventario.comando.reservar" "$EVID/logs-saga.txt" || true)
DUP_PED=$(grep -c "Mensaje duplicado tipo=inventario.evento.reservado" "$EVID/logs-saga.txt" || true)
CONF_PAG=$(grep -c '"msg":"Comando de cobro confirmado"' "$EVID/logs-saga.txt" || true)
verificar "Log de duplicado descartado en servicio-productos" "$([ "$DUP_PROD" -ge 1 ] && echo si || echo no)" "si"
verificar "Log de duplicado descartado en servicio-pedidos" "$([ "$DUP_PED" -ge 1 ] && echo si || echo no)" "si"
verificar "Segunda confirmación idempotente en servicio-pagos (2 logs con mismo eventId)" "$([ "$CONF_PAG" -ge 2 ] && echo si || echo no)" "si"

titulo "Resultado"
echo "Esperado: republicar mensajes con el mismo eventId en los tres servicios recibe ACK sin volver a descontar stock ni saldo y sin duplicar reservas, cobros, transiciones ni filas de outbox."
echo "Obtenido: pedidoId=$PEDIDO_ID stock=$STOCK_ANTES->$STOCK_DESPUES saldo_centavos=$SALDO_ANTES->$SALDO_DESPUES reservas=$RESERVAS_FINAL cobros=$COBROS_FINAL dup_logs(prod=$DUP_PROD,ped=$DUP_PED,pag_acks=$CONF_PAG) fallos=$fallos"
if [ "$fallos" -eq 0 ]; then
    echo "Conclusión: P04 OK"
else
    echo "Conclusión: P04 FALLA ($fallos comprobaciones fallidas)"
    exit 1
fi
