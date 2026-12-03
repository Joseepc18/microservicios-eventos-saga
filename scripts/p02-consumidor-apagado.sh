#!/usr/bin/env bash
# P02 · Consumidor apagado y mensajes pendientes en la cola.
# Apaga el consumidor AMQP en las dos instancias de servicio-productos
# (SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=false), comprueba que el servicio REST sigue
# respondiendo, crea un pedido (202 PENDIENTE) y verifica que el comando inventario.comando.reservar
# se publica desde el outbox y queda retenido en inventario.comandos sin consumirse ni producir
# efectos prematuros. Al terminar restaura el consumidor para dejar el entorno limpio.
#
# Uso: scripts/p02-consumidor-apagado.sh [cantidad]

. "$(dirname "$0")/lib/comun.sh"
CANTIDAD=${1:-2}
MEDIO_PAGO="${MEDIO_PAGO_ID:-mp-demo-1}"
iniciar_evidencia P02 "Consumidor apagado y mensajes pendientes en la cola"

CONSUMIDOR_APAGADO=0
limpiar() {
    if [ "$CONSUMIDOR_APAGADO" -eq 1 ]; then
        echo "Restaurando consumidores de servicio-productos..."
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

crear_producto p02
STOCK_ANTES=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id = $PRODUCTO_ID")
SALDO_ANTES=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id = '$MEDIO_PAGO'")
echo "Estado inicial: productoId=$PRODUCTO_ID stock=$STOCK_ANTES | medio=$MEDIO_PAGO saldo_centavos=$SALDO_ANTES"

titulo "2. Apagar consumidor AMQP en ambas instancias de servicio-productos"
CONSUMIDOR_APAGADO=1
echo "$(hora) Recreando servicio-productos-1 y servicio-productos-2 con SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=false"
configurar_consumidor_productos false
rmq_mostrar_colas

CONSUMIDORES_INV=$(rmq_cola_consumidores inventario.comandos)
READY_ANTES=$(rmq_cola_ready inventario.comandos)
verificar "Consumidores activos en inventario.comandos" "$CONSUMIDORES_INV" "0"

r_rest=$(http GET "/api/productos/${PRODUCTO_ID}" "p02-rest-productos")
echo "$(hora) GET /api/productos/${PRODUCTO_ID} -> $r_rest"
verificar "REST de servicio-productos responde 200 con consumidor apagado" "${r_rest%% *}" "200"

titulo "3. Crear pedido con consumidor de inventario apagado"
r=$(http POST /api/pedidos "p02-crear-pedido" \
    '{"productoId":'"$PRODUCTO_ID"',"cantidad":'"$CANTIDAD"',"medioPagoId":"'"$MEDIO_PAGO"'"}')
HTTP_CODE="${r%% *}"
PEDIDO_ID=$(id_respuesta)
CORR_ID=$(campo_json_texto correlationId)
ESTADO_INICIAL=$(campo_json_texto estado)
echo "$(hora) POST /api/pedidos [p02-crear-pedido] -> $r"
[ -f "$CUERPO" ] && cat "$CUERPO"; echo
verificar "Código HTTP inicial de POST /api/pedidos" "$HTTP_CODE" "202"
verificar "Estado inicial del pedido" "$ESTADO_INICIAL" "PENDIENTE"
[ -n "$PEDIDO_ID" ] && [ -n "$CORR_ID" ] || { echo "No se obtuvo pedidoId o correlationId"; exit 1; }

# Esperar a que el outbox de pedidos publique inventario.comando.reservar hacia RabbitMQ.
i=0
ENVIADO=""
while [ "$i" -lt 15 ]; do
    ENVIADO=$(sql_valor primary pedidos_db "SELECT count(*) FROM outbox WHERE correlation_id = '$CORR_ID' AND tipo = 'inventario.comando.reservar' AND enviado_en IS NOT NULL")
    [ "$ENVIADO" = "1" ] && break
    i=$((i + 1))
    sleep 1
done
# Espera adicional para comprobar que el mensaje permanece retenido en la cola.
sleep 3

titulo "4. Verificar mensaje pendiente en inventario.comandos y estado PENDIENTE"
rmq_mostrar_colas
READY_DESPUES=$(rmq_cola_ready inventario.comandos)
CONSUMIDORES_DESPUES=$(rmq_cola_consumidores inventario.comandos)

sql primary pedidos_db "SELECT id, tipo, event_id, (enviado_en IS NOT NULL) AS enviado FROM outbox WHERE correlation_id = '$CORR_ID' ORDER BY id"
sql primary pedidos_db "SELECT id, pedido_id, estado_anterior, estado, motivo FROM pedido_transicion WHERE pedido_id = $PEDIDO_ID ORDER BY id"

r_ped=$(http GET "/api/pedidos/${PEDIDO_ID}?consistencia=fuerte" "p02-consultar-pedido")
echo "$(hora) GET /api/pedidos/${PEDIDO_ID}?consistencia=fuerte -> $r_ped"
[ -f "$CUERPO" ] && cat "$CUERPO"; echo
ESTADO_ACTUAL=$(campo_json_texto estado)

STOCK_ACTUAL=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id = $PRODUCTO_ID")
RESERVAS_ACTUAL=$(sql_valor primary productos_db "SELECT count(*) FROM reserva_inventario WHERE pedido_id = $PEDIDO_ID")
PROC_PROD=$(sql_valor primary productos_db "SELECT count(*) FROM mensaje_procesado WHERE correlation_id = '$CORR_ID'")
COBROS_ACTUAL=$(sql_valor primary pagos_db "SELECT count(*) FROM cobro WHERE pedido_id = $PEDIDO_ID")
SALDO_ACTUAL=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id = '$MEDIO_PAGO'")

verificar "Comando publicado desde pedidos_db.outbox" "$ENVIADO" "1"
verificar "Consumidores en inventario.comandos siguen en 0" "$CONSUMIDORES_DESPUES" "0"
verificar "Mensaje pendiente en inventario.comandos (messages_ready)" "$READY_DESPUES" "$((READY_ANTES + 1))"
verificar "Pedido permanece en PENDIENTE" "$ESTADO_ACTUAL" "PENDIENTE"
verificar "Reservas creadas en productos_db" "$RESERVAS_ACTUAL" "0"
verificar "Mensajes procesados en productos_db" "$PROC_PROD" "0"
verificar "Stock sin descontar en productos_db" "$STOCK_ACTUAL" "$STOCK_ANTES"
verificar "Cobros creados en pagos_db" "$COBROS_ACTUAL" "0"
verificar "Saldo sin descontar en pagos_db" "$SALDO_ACTUAL" "$SALDO_ANTES"

titulo "5. Logs correlacionados por correlationId (con consumidor apagado)"
guardar_logs_saga "$CORR_ID"
LOGS_PROD_RES=$(grep -c "SagaInventario.*reservadas" "$EVID/logs-saga.txt" || true)
verificar "Sin logs de reserva en servicio-productos mientras el consumidor está apagado" "$LOGS_PROD_RES" "0"

titulo "6. Restauración del entorno para mantener pruebas repetibles"
echo "$(hora) Encendiendo nuevamente los consumidores de servicio-productos (auto-startup=true)"
configurar_consumidor_productos true
CONSUMIDOR_APAGADO=0
esperar_estado_pedido "$PEDIDO_ID" "CONFIRMADO" 60
echo "$(hora) Entorno restaurado: pedido $PEDIDO_ID drenado a CONFIRMADO y consumidores activos=$(rmq_cola_consumidores inventario.comandos)"

titulo "Resultado"
echo "Esperado: con consumidores apagados (auto-startup=false), REST responde 200, POST /api/pedidos responde 202 PENDIENTE, el comando queda pendiente en inventario.comandos (ready=+1, consumers=0) y no hay reserva ni cobro prematuro."
echo "Obtenido: pedidoId=$PEDIDO_ID consumers=$CONSUMIDORES_DESPUES ready=$READY_ANTES->$READY_DESPUES estado=$ESTADO_ACTUAL reservas=$RESERVAS_ACTUAL cobros=$COBROS_ACTUAL stock=$STOCK_ANTES->$STOCK_ACTUAL fallos=$fallos"
if [ "$fallos" -eq 0 ]; then
    echo "Conclusión: P02 OK"
else
    echo "Conclusión: P02 FALLA ($fallos comprobaciones fallidas)"
    exit 1
fi
