#!/usr/bin/env bash
# P05 · Recuperación transitoria y límite de reintentos con DLQ.
# Uso: scripts/p05-reintentos.sh [cantidad: 1..100]
. "$(dirname "$0")/lib/pruebas-saga.sh"
iniciar_prueba P05 "Reintentos limitados y recuperación" \
    "Dos fallos transitorios y aprobación en el tercer intento; ante fallo persistente, tres reintentos y DLQ sin cobro. Al corregir la causa y reenviar el mismo comando, un único cobro."
cantidad_prueba "${1:-2}"

titulo "1. Precondiciones y datos propios de la prueba"
precondiciones_saga
DLQ_ANTES=$(cola_mensajes pagos.comandos.dlq)
[[ "$DLQ_ANTES" =~ ^[0-9]+$ ]] || { echo "No se pudo consultar la DLQ"; exit 1; }
crear_producto "p05-a-$RUN_ID"
crear_medio recuperable true 1000000 1000000 2
STOCK_A=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id=$PRODUCTO_ID")
SALDO_A=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id='$MEDIO_PAGO'")

titulo "2. Fallo transitorio: dos reintentos y recuperación automática"
solicitar_pedido "p05-recuperable-$RUN_ID" "$MEDIO_PAGO" "$CANTIDAD"
aceptar_pedido
PEDIDO_A=$PEDIDO_ID
CORR_A=$CORR_ID
esperar_estado_pedido "$PEDIDO_ID" CONFIRMADO 60
cat "$CUERPO"; echo
esperar_outboxes "$CORR_ID"
verificar "Fallos simulados persistidos" "$(sql_valor primary pagos_db "SELECT fallos FROM intento_cobro WHERE pedido_id=$PEDIDO_ID")" 2
verificar "Primer reintento registrado" "$(log_cantidad servicio-pagos "$CORR_ID" '"msg":"Fallo transitorio de cobro".*"reintento":1,')" 1
verificar "Segundo reintento registrado" "$(log_cantidad servicio-pagos "$CORR_ID" '"msg":"Fallo transitorio de cobro".*"reintento":2,')" 1
verificar "Sin tercer reintento" "$(log_cantidad servicio-pagos "$CORR_ID" '"msg":"Fallo transitorio de cobro".*"reintento":3,')" 0
verificar "Un solo cobro aprobado" "$(sql_valor primary pagos_db "SELECT count(*) FROM cobro WHERE pedido_id=$PEDIDO_ID AND estado='APROBADO'")" 1
verificar "Saldo descontado una vez" "$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id='$MEDIO_PAGO'")" "$((SALDO_A-MONTO_ESPERADO))"
verificar "Stock descontado una vez" "$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id=$PRODUCTO_ID")" "$((STOCK_A-CANTIDAD))"
verificar "Comando registrado solo al completarse" "$(sql_valor primary pagos_db "SELECT count(*) FROM mensaje_procesado WHERE correlation_id='$CORR_ID'")" 1
verificar "Evento de aprobación enviado" "$(tipos_outbox pagos_db "$CORR_ID")" pago.evento.aprobado
verificar "Transiciones sin duplicados" "$(transiciones_pedido "$PEDIDO_ID")" '->PENDIENTE|PENDIENTE->INVENTARIO_RESERVADO|INVENTARIO_RESERVADO->CONFIRMADO'
verificar "No llegó a DLQ el fallo recuperable" "$(cola_mensajes pagos.comandos.dlq)" "$DLQ_ANTES"
sql primary pagos_db "SELECT pedido_id, fallos FROM intento_cobro WHERE pedido_id=$PEDIDO_ID"
sql primary pagos_db "SELECT pedido_id, estado, monto_centavos FROM cobro WHERE pedido_id=$PEDIDO_ID"

titulo "3. Fallo persistente: cuatro entregas como máximo y DLQ"
crear_producto "p05-b-$RUN_ID"
crear_medio agotado true 1000000 1000000 10
STOCK_B=$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id=$PRODUCTO_ID")
SALDO_B=$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id='$MEDIO_PAGO'")
solicitar_pedido "p05-agotado-$RUN_ID" "$MEDIO_PAGO" "$CANTIDAD"
aceptar_pedido
PEDIDO_B=$PEDIDO_ID
# El comando puede aún no existir al recibir 202: se espera su creación tras la reserva.
esperar_valor pagos_db "SELECT COALESCE((SELECT fallos FROM intento_cobro WHERE pedido_id=$PEDIDO_ID),0)" 4 60
EVENTO_ORIGINAL=$(sql_valor primary pedidos_db "SELECT event_id FROM outbox WHERE correlation_id='$CORR_ID' AND tipo='pago.comando.procesar'")
[[ "$EVENTO_ORIGINAL" =~ ^[0-9a-f-]{36}$ ]] || exit 1
i=0
while [ "$(cola_mensajes pagos.comandos.dlq)" != "$((DLQ_ANTES+1))" ]; do
    i=$((i+1)); [ "$i" -le 30 ] || { echo "El comando no llegó a DLQ"; exit 1; }; sleep 1
done
for intento in 1 2 3; do
    verificar "Reintento limitado $intento/3" "$(log_cantidad servicio-pagos "$CORR_ID" '"msg":"Fallo transitorio de cobro".*"reintento":'"$intento"',')" 1
done
verificar "Una derivación a DLQ" "$(log_cantidad servicio-pagos "$CORR_ID" '"msg":"Comando descartado a DLQ".*"intentos":3,')" 1
verificar "Sin cobro tras agotar reintentos" "$(sql_valor primary pagos_db "SELECT count(*) FROM cobro WHERE pedido_id=$PEDIDO_ID")" 0
verificar "Sin procesado exitoso prematuro" "$(sql_valor primary pagos_db "SELECT count(*) FROM mensaje_procesado WHERE correlation_id='$CORR_ID'")" 0
verificar "Sin evento de pago prematuro" "$(sql_valor primary pagos_db "SELECT count(*) FROM outbox WHERE correlation_id='$CORR_ID'")" 0
verificar "Saldo intacto durante los fallos" "$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id='$MEDIO_PAGO'")" "$SALDO_B"
verificar "Saga esperando al participante" "$(sql_valor primary pedidos_db "SELECT estado FROM pedido WHERE id=$PEDIDO_ID")" INVENTARIO_RESERVADO
sql primary pagos_db "SELECT pedido_id, fallos FROM intento_cobro WHERE pedido_id=$PEDIDO_ID"
dc exec -T rabbitmq rabbitmqctl -q list_queues name messages consumers

titulo "4. Recuperación asistida del fallo persistente"
echo "Se corrige solo el medio creado por esta prueba y se reenvía el comando original desde Outbox."
echo "La copia agotada se conserva en DLQ como evidencia; no se purgan colas ni se fabrican eventos de respuesta."
sql primary pagos_db "UPDATE medio_pago SET fallos_transitorios=0 WHERE id='$MEDIO_PAGO'"
sql primary pedidos_db "UPDATE outbox SET enviado_en=NULL WHERE correlation_id='$CORR_ID' AND tipo='pago.comando.procesar'"
esperar_estado_pedido "$PEDIDO_ID" CONFIRMADO 45
cat "$CUERPO"; echo
esperar_outboxes "$CORR_ID"
verificar "Mismo eventId al reenviar" "$(sql_valor primary pedidos_db "SELECT event_id FROM outbox WHERE correlation_id='$CORR_ID' AND tipo='pago.comando.procesar'")" "$EVENTO_ORIGINAL"
verificar "Un único cobro tras recuperar" "$(sql_valor primary pagos_db "SELECT count(*) FROM cobro WHERE pedido_id=$PEDIDO_ID AND estado='APROBADO'")" 1
verificar "Saldo descontado una sola vez tras recuperar" "$(sql_valor primary pagos_db "SELECT saldo_centavos FROM medio_pago WHERE id='$MEDIO_PAGO'")" "$((SALDO_B-MONTO_ESPERADO))"
verificar "Inventario no se reservó otra vez" "$(sql_valor primary productos_db "SELECT stock FROM producto WHERE id=$PRODUCTO_ID")" "$((STOCK_B-CANTIDAD))"
verificar "Cuatro fallos, sin repetirlos al recuperar" "$(sql_valor primary pagos_db "SELECT fallos FROM intento_cobro WHERE pedido_id=$PEDIDO_ID")" 4
verificar "Un procesado final" "$(sql_valor primary pagos_db "SELECT count(*) FROM mensaje_procesado WHERE correlation_id='$CORR_ID'")" 1
verificar "Una respuesta final enviada" "$(tipos_outbox pagos_db "$CORR_ID")" pago.evento.aprobado
verificar "Transiciones finales sin duplicados" "$(transiciones_pedido "$PEDIDO_ID")" '->PENDIENTE|PENDIENTE->INVENTARIO_RESERVADO|INVENTARIO_RESERVADO->CONFIRMADO'
sql primary pedidos_db "SELECT pedido_id, estado_anterior, estado FROM pedido_transicion WHERE pedido_id=$PEDIDO_ID ORDER BY id"
sql primary pagos_db "SELECT pedido_id, estado, monto_centavos FROM cobro WHERE pedido_id=$PEDIDO_ID"

concluir_prueba "pedido recuperable=$PEDIDO_A (dos fallos, CONFIRMADO); pedido persistente=$PEDIDO_B (cuatro fallos, DLQ y CONFIRMADO tras corregir y reenviar); eventId=$EVENTO_ORIGINAL" \
    "La entrega está acotada y la recuperación conserva la idempotencia y los efectos de negocio."
