#!/usr/bin/env bash
# P10 · Caída de Go, error tratado sin cambios y recuperación automática del cliente Java.
# Uso: scripts/p10-go-caido.sh [cantidad: 1..100]
# EXIT/INT/TERM restauran servicio-pagos incluso si falla una comprobación.
. "$(dirname "$0")/lib/pruebas-saga.sh"
iniciar_prueba P10 "Servicio Go detenido y recuperación" \
    "Con Go detenido, POST devuelve 503 y no crea pedidos, reservas, cobros ni mensajes; al volver Go, la Saga se confirma sin reiniciar Java y cobra/reserva una sola vez."
cantidad_prueba "${1:-2}"

titulo "1. Precondiciones, datos y marcas de arranque"
precondiciones_saga
crear_producto "p10-$RUN_ID"
crear_medio valido true 1000000 1000000 0
STOCK_ANTES=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id=$PRODUCTO_ID")
SALDO_ANTES=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id='$MEDIO_PAGO'")
INICIO_GO=$(inicio_contenedor servicio-pagos)
INICIO_GW=$(inicio_contenedor api-gateway)
INICIO_PED=$(inicio_contenedor servicio-pedidos)
INICIO_PROD1=$(inicio_contenedor servicio-productos-1)
INICIO_PROD2=$(inicio_contenedor servicio-productos-2)

titulo "2. Detener únicamente servicio-pagos"
PAGOS_DETENIDO=1
dc stop servicio-pagos
exigir "Contenedor Go detenido" "$(dc ps -a --format '{{.State}}' servicio-pagos | tr -d '\r')" exited
r=$(http GET /actuator/health "p10-health-$RUN_ID")
verificar "Gateway sigue saludable" "${r%% *}" 200
r=$(http GET /api/pedidos "p10-listado-$RUN_ID")
verificar "Las consultas de pedidos siguen disponibles" "${r%% *}" 200

comprobar_fallo_sin_efectos() {
    local rid=$1 corr
    corr=$(correlacion_request "$rid")
    registrar_traza "$corr"
    verificar_log "Java registra el error real de la llamada gRPC" servicio-pedidos "$corr" 'PagosClient.*servicio-pagos no disponible'
    sin_efectos_para_corr "$corr"
    verificar "No se creó pedido para el producto" "$(sql_valor primary pedidos_db "SELECT count(*) FROM pedido WHERE producto_id=$PRODUCTO_ID")" 0
    verificar "No se reservó inventario" "$(sql_valor primary productos_db "SELECT count(*) FROM reserva_inventario WHERE producto_id=$PRODUCTO_ID")" 0
    verificar "Stock intacto sin Go" "$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id=$PRODUCTO_ID")" "$STOCK_ANTES"
    verificar "Saldo intacto sin Go" "$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id='$MEDIO_PAGO'")" "$SALDO_ANTES"
}

titulo "3. Dos solicitudes con el servicio Go caído"
for intento in 1 2; do
    rid="p10-caido-$intento-$RUN_ID"
    solicitar_pedido "$rid" "$MEDIO_PAGO" "$CANTIDAD"
    exigir "Error de dependencia tratado como HTTP 503" "$CODIGO" 503
    cp "$CUERPO" "$EVID/http-go-caido-$intento.json"
    verificar "Respuesta identifica el servicio de pagos" "$(grep -F -c 'El servicio de pagos no está disponible' "$CUERPO" || true)" 1
    comprobar_fallo_sin_efectos "$rid"
done

titulo "4. Iniciar Go y recuperar la creación sin reiniciar Java"
dc start servicio-pagos
esperar_saludable servicio-pagos 90
PAGOS_DETENIDO=0
i=0
while :; do
    i=$((i+1))
    rid="p10-recuperado-$i-$RUN_ID"
    solicitar_pedido "$rid" "$MEDIO_PAGO" "$CANTIDAD"
    if [ "$CODIGO" = 202 ]; then break; fi
    # El cliente puede estar todavía reconectando. Solo se repite un 503 comprobado sin efectos.
    exigir "Respuesta durante la reconexión" "$CODIGO" 503
    comprobar_fallo_sin_efectos "$rid"
    [ "$i" -lt 15 ] || { echo "El cliente Java no recuperó la conexión a Go"; exit 1; }
    sleep 1
done
aceptar_pedido
cp "$CUERPO" "$EVID/http-recuperado.json"
esperar_estado_pedido "$PEDIDO_ID" CONFIRMADO 45
cat "$CUERPO"; echo
esperar_outboxes "$CORR_ID"

titulo "5. Estado final, efectos únicos y procesos conservados"
verificar "Solo un pedido después de recuperar" "$(sql_valor primary pedidos_db "SELECT count(*) FROM pedido WHERE producto_id=$PRODUCTO_ID")" 1
verificar "Una reserva correcta" "$(sql_valor primary productos_db "SELECT count(*) FROM reserva_inventario WHERE pedido_id=$PEDIDO_ID AND estado='RESERVADA' AND cantidad=$CANTIDAD")" 1
verificar "Un cobro correcto" "$(sql_valor primary pagos_db "SELECT count(*) FROM cobro WHERE pedido_id=$PEDIDO_ID AND estado='APROBADO' AND monto_centavos=$MONTO_ESPERADO")" 1
verificar "Stock descontado una vez" "$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id=$PRODUCTO_ID")" "$((STOCK_ANTES-CANTIDAD))"
verificar "Saldo descontado una vez" "$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id='$MEDIO_PAGO'")" "$((SALDO_ANTES-MONTO_ESPERADO))"
verificar "Transiciones sin duplicados" "$(transiciones_pedido "$PEDIDO_ID")" '->PENDIENTE|PENDIENTE->INVENTARIO_RESERVADO|INVENTARIO_RESERVADO->CONFIRMADO'
verificar "Gateway sin reiniciar" "$(inicio_contenedor api-gateway)" "$INICIO_GW"
verificar "Pedidos sin reiniciar" "$(inicio_contenedor servicio-pedidos)" "$INICIO_PED"
verificar "Productos 1 sin reiniciar" "$(inicio_contenedor servicio-productos-1)" "$INICIO_PROD1"
verificar "Productos 2 sin reiniciar" "$(inicio_contenedor servicio-productos-2)" "$INICIO_PROD2"
verificar "Go sí tuvo un nuevo arranque" "$([ "$(inicio_contenedor servicio-pagos)" != "$INICIO_GO" ] && echo si || echo no)" si
verificar_log "Go responde tras recuperarse" servicio-pagos "$CORR_ID" '"msg":"Medio de pago validado".*"valido":true'
verificar_log "Java vuelve a usar la respuesta gRPC" servicio-pedidos "$CORR_ID" 'PagosClient.*Medio de pago validado'
sql primary pedidos_db "SELECT id, producto_id, estado FROM pedido WHERE producto_id=$PRODUCTO_ID"
sql primary pagos_db "SELECT pedido_id, estado, monto_centavos FROM cobro WHERE pedido_id=$PEDIDO_ID"
dc ps --format 'table {{.Service}}\t{{.Status}}'

concluir_prueba "dos POST con Go detenido=503 sin efectos; pedidoId=$PEDIDO_ID CONFIRMADO al recuperarse; Java sin reinicios; stock y saldo descontados una vez" \
    "La indisponibilidad de Go se trata sin asumir éxito y el cliente recupera la comunicación automáticamente."
