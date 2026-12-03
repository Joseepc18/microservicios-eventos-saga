#!/usr/bin/env bash
# P01 · Flujo exitoso completo de la Saga.
# Crea un pedido con un medio de pago con saldo (mp-demo-1) y comprueba la validación gRPC,
# las transiciones de estado, los eventos y el outbox en los tres servicios, el efecto persistido
# (pedido, stock y saldo) y el estado final CONFIRMADO.
#
# Uso: scripts/p01-flujo-exitoso.sh [cantidad]

. "$(dirname "$0")/lib/comun.sh"
CANTIDAD=${1:-2}
MEDIO_PAGO="${MEDIO_PAGO_ID:-mp-demo-1}"
iniciar_evidencia P01 "Flujo exitoso completo de la Saga"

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
echo "\$ docker compose ps --format 'table {{.Service}}\t{{.Status}}'"
dc ps --format 'table {{.Service}}\t{{.Status}}'
esperar_gateway 45

crear_producto p01
PRECIO_CENTAVOS=1000
MONTO_ESPERADO=$((PRECIO_CENTAVOS * CANTIDAD))
STOCK_ANTES=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id = $PRODUCTO_ID")
SALDO_ANTES=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id = '$MEDIO_PAGO'")
echo "Estado inicial: productoId=$PRODUCTO_ID stock=$STOCK_ANTES | medio=$MEDIO_PAGO saldo_centavos=$SALDO_ANTES"

titulo "2. Crear pedido (POST /api/pedidos)"
r=$(http POST /api/pedidos "p01-crear-pedido" \
    '{"productoId":'"$PRODUCTO_ID"',"cantidad":'"$CANTIDAD"',"medioPagoId":"'"$MEDIO_PAGO"'"}')
HTTP_CODE="${r%% *}"
PEDIDO_ID=$(id_respuesta)
CORR_ID=$(campo_json_texto correlationId)
ESTADO_INICIAL=$(campo_json_texto estado)
echo "$(hora) POST /api/pedidos [p01-crear-pedido] -> $r"
[ -f "$CUERPO" ] && cat "$CUERPO"; echo
verificar "Código HTTP inicial de POST /api/pedidos" "$HTTP_CODE" "202"
verificar "Estado inicial devuelto en la respuesta 202" "$ESTADO_INICIAL" "PENDIENTE"
[ -n "$PEDIDO_ID" ] && [ -n "$CORR_ID" ] || { echo "No se obtuvo pedidoId o correlationId"; exit 1; }

titulo "3. Esperar estado final CONFIRMADO (lectura crítica)"
esperar_estado_pedido "$PEDIDO_ID" "CONFIRMADO" 30
echo "$(hora) GET /api/pedidos/${PEDIDO_ID}?consistencia=fuerte -> 200"
cat "$CUERPO"; echo
ESTADO_FINAL=$(campo_json_texto estado)
verificar "Estado final en GET /api/pedidos/{id}?consistencia=fuerte" "$ESTADO_FINAL" "CONFIRMADO"

titulo "4. Transiciones registradas en pedidos_db"
sql primary pedidos_db "SELECT id, pedido_id, estado_anterior, estado, motivo, fecha FROM pedido_transicion WHERE pedido_id = $PEDIDO_ID ORDER BY id"
TRANSICIONES=$(sql_valor primary pedidos_db "SELECT string_agg(COALESCE(estado_anterior, '') || '->' || estado, '|' ORDER BY id) FROM pedido_transicion WHERE pedido_id = $PEDIDO_ID")
verificar "Secuencia de transiciones del pedido" "$TRANSICIONES" "->PENDIENTE|PENDIENTE->INVENTARIO_RESERVADO|INVENTARIO_RESERVADO->CONFIRMADO"

titulo "5. Eventos y Transactional Outbox en las tres bases"
sql primary pedidos_db "SELECT id, tipo, event_id, (enviado_en IS NOT NULL) AS enviado FROM outbox WHERE correlation_id = '$CORR_ID' ORDER BY id"
sql primary pedidos_db "SELECT tipo, event_id, procesado_en FROM mensaje_procesado WHERE correlation_id = '$CORR_ID' ORDER BY procesado_en"
sql primary productos_db "SELECT id, tipo, event_id, (enviado_en IS NOT NULL) AS enviado FROM outbox WHERE correlation_id = '$CORR_ID' ORDER BY id"
sql primary productos_db "SELECT tipo, event_id, procesado_en FROM mensaje_procesado WHERE correlation_id = '$CORR_ID' ORDER BY procesado_en"
sql primary pagos_db "SELECT id, tipo, event_id, (enviado_en IS NOT NULL) AS enviado FROM outbox WHERE correlation_id = '$CORR_ID' ORDER BY id"
sql primary pagos_db "SELECT tipo, event_id, procesado_en FROM mensaje_procesado WHERE correlation_id = '$CORR_ID' ORDER BY procesado_en"

OUTBOX_PED=$(sql_valor primary pedidos_db "SELECT string_agg(tipo, '|' ORDER BY id) FROM outbox WHERE correlation_id = '$CORR_ID' AND enviado_en IS NOT NULL")
PROC_PED=$(sql_valor primary pedidos_db "SELECT string_agg(tipo, '|' ORDER BY procesado_en) FROM mensaje_procesado WHERE correlation_id = '$CORR_ID'")
OUTBOX_PROD=$(sql_valor primary productos_db "SELECT string_agg(tipo, '|' ORDER BY id) FROM outbox WHERE correlation_id = '$CORR_ID' AND enviado_en IS NOT NULL")
PROC_PROD=$(sql_valor primary productos_db "SELECT string_agg(tipo, '|' ORDER BY procesado_en) FROM mensaje_procesado WHERE correlation_id = '$CORR_ID'")
OUTBOX_PAG=$(sql_valor primary pagos_db "SELECT string_agg(tipo, '|' ORDER BY id) FROM outbox WHERE correlation_id = '$CORR_ID' AND enviado_en IS NOT NULL")
PROC_PAG=$(sql_valor primary pagos_db "SELECT string_agg(tipo, '|' ORDER BY procesado_en) FROM mensaje_procesado WHERE correlation_id = '$CORR_ID'")

verificar "Outbox enviado en pedidos_db" "$OUTBOX_PED" "inventario.comando.reservar|pago.comando.procesar"
verificar "Eventos procesados en pedidos_db" "$PROC_PED" "inventario.evento.reservado|pago.evento.aprobado"
verificar "Outbox enviado en productos_db" "$OUTBOX_PROD" "inventario.evento.reservado"
verificar "Comandos procesados en productos_db" "$PROC_PROD" "inventario.comando.reservar"
verificar "Outbox enviado en pagos_db" "$OUTBOX_PAG" "pago.evento.aprobado"
verificar "Comandos procesados en pagos_db" "$PROC_PAG" "pago.comando.procesar"

titulo "6. Efecto persistido (pedido, stock y saldo)"
sql primary pedidos_db "SELECT id, producto_id, cantidad, total, medio_pago_id, estado, motivo FROM pedido WHERE id = $PEDIDO_ID"
sql primary productos_db "SELECT id, nombre, stock FROM producto WHERE id = $PRODUCTO_ID"
sql primary productos_db "SELECT id, pedido_id, producto_id, cantidad, estado FROM reserva_inventario WHERE pedido_id = $PEDIDO_ID"
sql primary pagos_db "SELECT id, activo, limite_centavos, saldo_centavos FROM medio_pago WHERE id = '$MEDIO_PAGO'"
sql primary pagos_db "SELECT id, pedido_id, medio_pago_id, monto_centavos, estado, motivo FROM cobro WHERE pedido_id = $PEDIDO_ID"

STOCK_DESPUES=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id = $PRODUCTO_ID")
RESERVA_ESTADO=$(sql_valor primary productos_db "SELECT estado || ':' || cantidad FROM reserva_inventario WHERE pedido_id = $PEDIDO_ID")
SALDO_DESPUES=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id = '$MEDIO_PAGO'")
COBRO_ESTADO=$(sql_valor primary pagos_db "SELECT estado || ':' || monto_centavos FROM cobro WHERE pedido_id = $PEDIDO_ID")

verificar "Stock descontado en productos_db" "$STOCK_DESPUES" "$((STOCK_ANTES - CANTIDAD))"
verificar "Reserva registrada en productos_db" "$RESERVA_ESTADO" "RESERVADA:$CANTIDAD"
verificar "Saldo descontado en pagos_db" "$SALDO_DESPUES" "$((SALDO_ANTES - MONTO_ESPERADO))"
verificar "Cobro aprobado en pagos_db" "$COBRO_ESTADO" "APROBADO:$MONTO_ESPERADO"

titulo "7. Logs correlacionados por correlationId"
guardar_logs_saga "$CORR_ID"
LOGS_PED=$(grep -c "PagosClient.*Medio de pago validado" "$EVID/logs-saga.txt" || true)
LOGS_PROD=$(grep -c "SagaInventario.*reservadas" "$EVID/logs-saga.txt" || true)
LOGS_PAG_GRPC=$(grep -c '"msg":"Medio de pago validado"' "$EVID/logs-saga.txt" || true)
LOGS_PAG_COBRO=$(grep -c '"msg":"Comando de cobro confirmado"' "$EVID/logs-saga.txt" || true)
verificar "Log de validación gRPC en servicio-pedidos" "$([ "$LOGS_PED" -ge 1 ] && echo si || echo no)" "si"
verificar "Log de reserva en servicio-productos" "$([ "$LOGS_PROD" -ge 1 ] && echo si || echo no)" "si"
verificar "Log de validación gRPC en servicio-pagos" "$([ "$LOGS_PAG_GRPC" -ge 1 ] && echo si || echo no)" "si"
verificar "Log de cobro confirmado en servicio-pagos" "$([ "$LOGS_PAG_COBRO" -ge 1 ] && echo si || echo no)" "si"

titulo "Resultado"
echo "Esperado: POST 202 PENDIENTE, transiciones PENDIENTE -> INVENTARIO_RESERVADO -> CONFIRMADO, todos los mensajes enviados/procesados y stock/saldo descontados una sola vez."
echo "Obtenido: pedidoId=$PEDIDO_ID estado=$ESTADO_FINAL transiciones=$TRANSICIONES stock=$STOCK_ANTES->$STOCK_DESPUES saldo_centavos=$SALDO_ANTES->$SALDO_DESPUES fallos=$fallos"
if [ "$fallos" -eq 0 ]; then
    echo "Conclusión: P01 OK"
else
    echo "Conclusión: P01 FALLA ($fallos comprobaciones fallidas)"
    exit 1
fi
