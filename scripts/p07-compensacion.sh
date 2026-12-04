#!/usr/bin/env bash
# P07 · Un cobro sin saldo libera la reserva y termina RECHAZADO.
# Uso: scripts/p07-compensacion.sh [cantidad: 1..100]
. "$(dirname "$0")/lib/pruebas-saga.sh"
iniciar_prueba P07 "Compensación tras rechazo del cobro" \
    "El medio activo sin saldo supera gRPC; el cobro se rechaza, la reserva se libera y el pedido termina RECHAZADO con stock y saldo intactos."
cantidad_prueba "${1:-2}"

titulo "1. Precondiciones y datos propios"
precondiciones_saga
crear_producto "p07-$RUN_ID"
crear_medio sinsaldo true 1000000 0 0
STOCK_ANTES=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id=$PRODUCTO_ID")
SALDO_ANTES=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id='$MEDIO_PAGO'")

titulo "2. Crear el pedido y esperar la compensación automática"
solicitar_pedido "p07-crear-$RUN_ID" "$MEDIO_PAGO" "$CANTIDAD"
aceptar_pedido
esperar_estado_pedido "$PEDIDO_ID" RECHAZADO 45
cat "$CUERPO"; echo
esperar_outboxes "$CORR_ID"
verificar "Motivo final conservado" "$(sql_valor primary pedidos_db "SELECT motivo FROM pedido WHERE id=$PEDIDO_ID")" 'Saldo insuficiente'
verificar "Transiciones de compensación" "$(transiciones_pedido "$PEDIDO_ID")" '->PENDIENTE|PENDIENTE->INVENTARIO_RESERVADO|INVENTARIO_RESERVADO->COMPENSANDO|COMPENSANDO->RECHAZADO'
sql primary pedidos_db "SELECT pedido_id, estado_anterior, estado, motivo FROM pedido_transicion WHERE pedido_id=$PEDIDO_ID ORDER BY id"

titulo "3. Verificar los efectos y sus eventos persistidos"
verificar "Stock restituido" "$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id=$PRODUCTO_ID")" "$STOCK_ANTES"
verificar "Una sola reserva liberada" "$(sql_valor primary productos_db "SELECT count(*) FROM reserva_inventario WHERE pedido_id=$PEDIDO_ID AND estado='LIBERADA' AND cantidad=$CANTIDAD")" 1
verificar "Saldo intacto" "$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id='$MEDIO_PAGO'")" "$SALDO_ANTES"
verificar "Un solo cobro rechazado" "$(sql_valor primary pagos_db "SELECT count(*) FROM cobro WHERE pedido_id=$PEDIDO_ID AND estado='RECHAZADO' AND motivo='Saldo insuficiente' AND monto_centavos=$MONTO_ESPERADO")" 1
verificar "Comandos de reserva, cobro y compensación" "$(tipos_outbox pedidos_db "$CORR_ID")" 'inventario.comando.reservar|pago.comando.procesar|inventario.comando.liberar'
verificar "Eventos de inventario enviados" "$(tipos_outbox productos_db "$CORR_ID")" 'inventario.evento.reservado|inventario.evento.liberado'
verificar "Evento de pago enviado" "$(tipos_outbox pagos_db "$CORR_ID")" pago.evento.rechazado
verificar "Tres eventos procesados por pedidos" "$(sql_valor primary pedidos_db "SELECT count(*) FROM mensaje_procesado WHERE correlation_id='$CORR_ID'")" 3
verificar "Dos comandos procesados por inventario" "$(sql_valor primary productos_db "SELECT count(*) FROM mensaje_procesado WHERE correlation_id='$CORR_ID'")" 2
verificar "Un comando procesado por pagos" "$(sql_valor primary pagos_db "SELECT count(*) FROM mensaje_procesado WHERE correlation_id='$CORR_ID'")" 1
sql primary productos_db "SELECT pedido_id, producto_id, cantidad, estado FROM reserva_inventario WHERE pedido_id=$PEDIDO_ID"
sql primary pagos_db "SELECT pedido_id, estado, motivo, monto_centavos FROM cobro WHERE pedido_id=$PEDIDO_ID"
sql primary pagos_db "SELECT id, saldo_centavos FROM medio_pago WHERE id='$MEDIO_PAGO'"
for base in pedidos_db productos_db pagos_db; do
    sql primary "$base" "SELECT tipo, event_id, enviado_en FROM outbox WHERE correlation_id='$CORR_ID' ORDER BY id"
done

titulo "4. Trazas reales de validación, reserva y liberación"
verificar_log "Go aceptó el medio sin saldo en gRPC" servicio-pagos "$CORR_ID" '"msg":"Medio de pago validado".*"valido":true'
verificar_log "Java usó la respuesta gRPC válida" servicio-pedidos "$CORR_ID" 'PagosClient.*Medio de pago validado'
verificar "Una reserva en logs" "$(log_cantidad 'servicio-productos-1 servicio-productos-2' "$CORR_ID" 'SagaInventario.*reservadas')" 1
verificar "Una liberación en logs" "$(log_cantidad 'servicio-productos-1 servicio-productos-2' "$CORR_ID" 'SagaInventario.*liberadas')" 1
concluir_prueba "pedidoId=$PEDIDO_ID, estado=RECHAZADO, motivo=Saldo insuficiente, reserva=LIBERADA, stock=$STOCK_ANTES, saldo_centavos=$SALDO_ANTES" \
    "El rechazo de negocio ejecuta la compensación y deja las tres bases en un estado coherente."
