#!/usr/bin/env bash
# P09 · El cliente Java consulta Go por gRPC y usa el resultado antes de persistir.
# Uso: scripts/p09-grpc.sh
. "$(dirname "$0")/lib/pruebas-saga.sh"
iniciar_prueba P09 "Validación gRPC real y uso de la respuesta" \
    "Java y Go comparten correlationId y monto: un medio válido permite 202 y CONFIRMADO; inexistente, inactivo o sobre límite devuelven 422 sin crear pedido ni efectos."

titulo "1. Precondiciones y medios independientes"
precondiciones_saga
crear_producto "p09-$RUN_ID"
crear_medio valido true 1500 10000 0
MEDIO_VALIDO=$MEDIO_PAGO
crear_medio inactivo false 1500 10000 0
MEDIO_INACTIVO=$MEDIO_PAGO
MEDIO_INEXISTENTE="mp-p09-$RUN_ID-inexistente"
STOCK_ANTES=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id=$PRODUCTO_ID")

titulo "2. Go devuelve válido y Java inicia la Saga"
solicitar_pedido "p09-valido-$RUN_ID" "$MEDIO_VALIDO" 1
aceptar_pedido
PEDIDO_VALIDO=$PEDIDO_ID
cp "$CUERPO" "$EVID/http-valido.json"
CORR_JAVA=$(correlacion_request "p09-valido-$RUN_ID")
verificar "correlationId del HTTP coincide con el cliente Java" "$CORR_JAVA" "$CORR_ID"
verificar_log "Go validó el mismo monto y correlationId" servicio-pagos "$CORR_ID" '"msg":"Medio de pago validado".*"montoCentavos":1000,.*"valido":true'
verificar_log "Java usó el resultado válido de Go" servicio-pedidos "$CORR_ID" 'PagosClient.*Medio de pago validado por servicio-pagos: montoCentavos=1000'
esperar_estado_pedido "$PEDIDO_ID" CONFIRMADO 45
cat "$CUERPO"; echo
esperar_outboxes "$CORR_ID"
verificar "Total persistido calculado en centavos" "$(sql_valor primary pedidos_db "SELECT (total*100)::bigint FROM pedido WHERE id=$PEDIDO_ID")" 1000
verificar "Stock reservado una sola vez" "$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id=$PRODUCTO_ID")" "$((STOCK_ANTES-1))"
verificar "Un cobro y descuento coherente" "$(sql_valor primary pagos_db "SELECT count(*) FROM cobro WHERE pedido_id=$PEDIDO_ID AND estado='APROBADO' AND monto_centavos=1000")" 1
verificar "Saldo después del único cobro válido" "$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id='$MEDIO_VALIDO'")" 9000

probar_rechazo() {
    local caso=$1 medio=$2 cantidad=$3 enum=$4 texto=$5 monto=$6 corr
    titulo "Rechazo gRPC: $caso"
    solicitar_pedido "p09-$caso-$RUN_ID" "$medio" "$cantidad"
    exigir "Java convierte la respuesta negativa en HTTP 422 ($caso)" "$CODIGO" 422
    cp "$CUERPO" "$EVID/http-$caso.json"
    verificar "Motivo usado en la respuesta HTTP ($caso)" "$(campo_json_texto message)" "Medio de pago no válido: $texto"
    corr=$(correlacion_request "p09-$caso-$RUN_ID")
    registrar_traza "$corr"
    echo "correlationId de la llamada rechazada: $corr"
    verificar_log "Respuesta negativa del servidor Go ($caso)" servicio-pagos "$corr" '"msg":"Medio de pago validado".*"montoCentavos":'"$monto"',.*"valido":false.*"motivo":"'"$enum"'"'
    verificar_log "El cliente Java recibió ese rechazo ($caso)" servicio-pedidos "$corr" "PagosClient.*Medio de pago rechazado por servicio-pagos: $enum"
    sin_efectos_para_corr "$corr"
    verificar "Solo existe el pedido válido de este producto ($caso)" "$(sql_valor primary pedidos_db "SELECT count(*) FROM pedido WHERE producto_id=$PRODUCTO_ID")" 1
    verificar "Sin reserva adicional ($caso)" "$(sql_valor primary productos_db "SELECT count(*) FROM reserva_inventario WHERE producto_id=$PRODUCTO_ID")" 1
    verificar "Stock intacto tras el rechazo ($caso)" "$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id=$PRODUCTO_ID")" "$((STOCK_ANTES-1))"
}

titulo "3. El resultado gRPC impide iniciar pedidos inválidos"
probar_rechazo inexistente "$MEDIO_INEXISTENTE" 1 MOTIVO_RECHAZO_MEDIO_PAGO_INEXISTENTE 'el medio de pago no existe' 1000
probar_rechazo inactivo "$MEDIO_INACTIVO" 1 MOTIVO_RECHAZO_MEDIO_PAGO_INACTIVO 'el medio de pago está inactivo' 1000
probar_rechazo limite "$MEDIO_VALIDO" 2 MOTIVO_RECHAZO_MONTO_SUPERA_LIMITE 'el monto supera el límite por operación' 2000
verificar "Saldo válido conservado después de los rechazos" "$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id='$MEDIO_VALIDO'")" 9000
verificar "Saldo inactivo intacto" "$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id='$MEDIO_INACTIVO'")" 10000
sql primary pedidos_db "SELECT id, producto_id, medio_pago_id, total, estado FROM pedido WHERE producto_id=$PRODUCTO_ID ORDER BY id"
sql primary pagos_db "SELECT id, activo, limite_centavos, saldo_centavos FROM medio_pago WHERE id IN ('$MEDIO_VALIDO','$MEDIO_INACTIVO') ORDER BY id"

concluir_prueba "pedido válido=$PEDIDO_VALIDO CONFIRMADO; inexistente, inactivo y sobre límite=422 sin persistencia; saldo válido=9000, saldo inactivo=10000" \
    "La llamada cruza Java y Go de verdad; su respuesta decide si se inicia la Saga o se rechaza antes de escribir."
