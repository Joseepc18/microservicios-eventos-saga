#!/usr/bin/env bash
# P03 · Consumidor encendido y convergencia al estado esperado.
# Parte de un entorno limpio: apaga el consumidor de servicio-productos, genera un pedido que
# queda en PENDIENTE con su comando retenido en inventario.comandos, vuelve a encender el
# consumidor en las dos instancias (SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=true) y verifica
# que el mensaje se consume y la Saga converge a CONFIRMADO sin pérdida ni duplicación.
#
# Uso: scripts/p03-recuperacion-consumidor.sh [cantidad]

. "$(dirname "$0")/lib/comun.sh"
CANTIDAD=${1:-2}
MEDIO_PAGO="${MEDIO_PAGO_ID:-mp-demo-1}"
iniciar_evidencia P03 "Consumidor encendido y convergencia al estado esperado"

CONSUMIDOR_APAGADO=0
limpiar() {
    if [ "$CONSUMIDOR_APAGADO" -eq 1 ]; then
        echo "Restaurando consumidores de servicio-productos tras salida anticipada..."
        SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=true \
            dc up -d --no-deps --force-recreate servicio-productos-1 servicio-productos-2 >/dev/null 2>&1 || true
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

titulo "1. Precondiciones y estado inicial"
for s in primary discovery-server api-gateway servicio-productos-1 servicio-productos-2 servicio-pedidos servicio-pagos rabbitmq; do
    esperar_saludable "$s" 60
done
esperar_gateway 45

crear_producto p03
PRECIO_CENTAVOS=1000
MONTO_ESPERADO=$((PRECIO_CENTAVOS * CANTIDAD))
STOCK_ANTES=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id = $PRODUCTO_ID")
SALDO_ANTES=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id = '$MEDIO_PAGO'")
echo "Estado inicial: productoId=$PRODUCTO_ID stock=$STOCK_ANTES | medio=$MEDIO_PAGO saldo_centavos=$SALDO_ANTES"

titulo "2. Preparar mensaje pendiente con el consumidor de inventario apagado"
CONSUMIDOR_APAGADO=1
echo "$(hora) Apagando consumidores de servicio-productos (auto-startup=false)"
configurar_consumidor_productos false
READY_ANTES=$(rmq_cola_ready inventario.comandos)

r=$(http POST /api/pedidos "p03-crear-pedido" \
    '{"productoId":'"$PRODUCTO_ID"',"cantidad":'"$CANTIDAD"',"medioPagoId":"'"$MEDIO_PAGO"'"}')
HTTP_CODE="${r%% *}"
PEDIDO_ID=$(id_respuesta)
CORR_ID=$(campo_json_texto correlationId)
ESTADO_INICIAL=$(campo_json_texto estado)
echo "$(hora) POST /api/pedidos [p03-crear-pedido] -> $r"
[ -f "$CUERPO" ] && cat "$CUERPO"; echo
verificar "Código HTTP de POST /api/pedidos" "$HTTP_CODE" "202"
verificar "Estado inicial del pedido" "$ESTADO_INICIAL" "PENDIENTE"
[ -n "$PEDIDO_ID" ] && [ -n "$CORR_ID" ] || { echo "No se obtuvo pedidoId o correlationId"; exit 1; }

i=0
ENVIADO=""
while [ "$i" -lt 15 ]; do
    ENVIADO=$(sql_valor primary pedidos_db "SELECT count(*) FROM outbox WHERE correlation_id = '$CORR_ID' AND tipo = 'inventario.comando.reservar' AND enviado_en IS NOT NULL")
    [ "$ENVIADO" = "1" ] && break
    i=$((i + 1))
    sleep 1
done
sleep 2

rmq_mostrar_colas
READY_PENDIENTE=$(rmq_cola_ready inventario.comandos)
CONSUMIDORES_APAGADOS=$(rmq_cola_consumidores inventario.comandos)
verificar "Consumidores antes de recuperar" "$CONSUMIDORES_APAGADOS" "0"
verificar "Mensaje acumulado en inventario.comandos antes de recuperar" "$READY_PENDIENTE" "$((READY_ANTES + 1))"

titulo "3. Encender el consumidor de servicio-productos y esperar convergencia"
T_START=$(date -u +%s)
echo "$(hora) Encendiendo consumidores de servicio-productos (auto-startup=true)"
configurar_consumidor_productos true
CONSUMIDOR_APAGADO=0

esperar_estado_pedido "$PEDIDO_ID" "CONFIRMADO" 60
T_CONF=$(date -u +%s)
echo "$(hora) Pedido $PEDIDO_ID convergió a CONFIRMADO $((T_CONF - T_START)) s después de iniciar la recuperación"
cat "$CUERPO"; echo
ESTADO_FINAL=$(campo_json_texto estado)
verificar "Estado final tras encender el consumidor" "$ESTADO_FINAL" "CONFIRMADO"

titulo "4. Comprobar cola drenada, transiciones y efecto persistido"
rmq_mostrar_colas
READY_FINAL=$(rmq_cola_ready inventario.comandos)
CONSUMIDORES_FINAL=$(rmq_cola_consumidores inventario.comandos)

sql primary pedidos_db "SELECT id, pedido_id, estado_anterior, estado, motivo, fecha FROM pedido_transicion WHERE pedido_id = $PEDIDO_ID ORDER BY id"
sql primary pedidos_db "SELECT id, tipo, event_id, (enviado_en IS NOT NULL) AS enviado FROM outbox WHERE correlation_id = '$CORR_ID' ORDER BY id"
sql primary productos_db "SELECT id, pedido_id, producto_id, cantidad, estado FROM reserva_inventario WHERE pedido_id = $PEDIDO_ID"
sql primary pagos_db "SELECT id, pedido_id, medio_pago_id, monto_centavos, estado, motivo FROM cobro WHERE pedido_id = $PEDIDO_ID"

TRANSICIONES=$(sql_valor primary pedidos_db "SELECT string_agg(COALESCE(estado_anterior, '') || '->' || estado, '|' ORDER BY id) FROM pedido_transicion WHERE pedido_id = $PEDIDO_ID")
STOCK_DESPUES=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id = $PRODUCTO_ID")
RESERVA_ESTADO=$(sql_valor primary productos_db "SELECT estado || ':' || cantidad FROM reserva_inventario WHERE pedido_id = $PEDIDO_ID")
SALDO_DESPUES=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id = '$MEDIO_PAGO'")
COBRO_ESTADO=$(sql_valor primary pagos_db "SELECT estado || ':' || monto_centavos FROM cobro WHERE pedido_id = $PEDIDO_ID")
PROC_PED=$(sql_valor primary pedidos_db "SELECT count(*) FROM mensaje_procesado WHERE correlation_id = '$CORR_ID'")
PROC_PROD=$(sql_valor primary productos_db "SELECT count(*) FROM mensaje_procesado WHERE correlation_id = '$CORR_ID'")
PROC_PAG=$(sql_valor primary pagos_db "SELECT count(*) FROM mensaje_procesado WHERE correlation_id = '$CORR_ID'")

verificar "Consumidores activos tras recuperación" "$CONSUMIDORES_FINAL" "2"
verificar "Cola inventario.comandos drenada (messages_ready=0)" "$READY_FINAL" "0"
verificar "Secuencia exacta de transiciones" "$TRANSICIONES" "->PENDIENTE|PENDIENTE->INVENTARIO_RESERVADO|INVENTARIO_RESERVADO->CONFIRMADO"
verificar "Stock descontado una sola vez" "$STOCK_DESPUES" "$((STOCK_ANTES - CANTIDAD))"
verificar "Reserva registrada en productos_db" "$RESERVA_ESTADO" "RESERVADA:$CANTIDAD"
verificar "Saldo descontado una sola vez" "$SALDO_DESPUES" "$((SALDO_ANTES - MONTO_ESPERADO))"
verificar "Cobro aprobado en pagos_db" "$COBRO_ESTADO" "APROBADO:$MONTO_ESPERADO"
verificar "Mensajes procesados en pedidos_db" "$PROC_PED" "2"
verificar "Mensajes procesados en productos_db" "$PROC_PROD" "1"
verificar "Mensajes procesados en pagos_db" "$PROC_PAG" "1"

titulo "5. Logs correlacionados por correlationId"
guardar_logs_saga "$CORR_ID"
LOGS_PROD=$(grep -c "SagaInventario.*reservadas" "$EVID/logs-saga.txt" || true)
LOGS_PAG=$(grep -c '"msg":"Comando de cobro confirmado"' "$EVID/logs-saga.txt" || true)
verificar "Log de reserva en servicio-productos tras encender consumidor" "$([ "$LOGS_PROD" -ge 1 ] && echo si || echo no)" "si"
verificar "Log de cobro confirmado en servicio-pagos" "$([ "$LOGS_PAG" -ge 1 ] && echo si || echo no)" "si"

titulo "Resultado"
echo "Esperado: tras encender el consumidor de servicio-productos (auto-startup=true), el mensaje pendiente en inventario.comandos se drena y el pedido converge a CONFIRMADO sin pérdida ni duplicados."
echo "Obtenido: pedidoId=$PEDIDO_ID ready=$READY_PENDIENTE->$READY_FINAL consumers=$CONSUMIDORES_APAGADOS->$CONSUMIDORES_FINAL estado=$ESTADO_FINAL stock=$STOCK_ANTES->$STOCK_DESPUES saldo_centavos=$SALDO_ANTES->$SALDO_DESPUES fallos=$fallos"
if [ "$fallos" -eq 0 ]; then
    echo "Conclusión: P03 OK"
else
    echo "Conclusión: P03 FALLA ($fallos comprobaciones fallidas)"
    exit 1
fi
