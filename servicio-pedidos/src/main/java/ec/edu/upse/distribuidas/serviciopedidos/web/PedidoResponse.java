package ec.edu.upse.distribuidas.serviciopedidos.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import ec.edu.upse.distribuidas.serviciopedidos.dominio.EstadoPedido;
import ec.edu.upse.distribuidas.serviciopedidos.dominio.Pedido;
import ec.edu.upse.distribuidas.serviciopedidos.dominio.TransicionPedido;
import ec.edu.upse.distribuidas.serviciopedidos.servicio.DetallePedido;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** El historial solo aparece al consultar un pedido por su id. */
public record PedidoResponse(Long id, Long productoId, Integer cantidad, BigDecimal total, String medioPagoId,
                             EstadoPedido estado, String motivo, UUID correlationId, Instant fecha,
                             @JsonInclude(JsonInclude.Include.NON_NULL) List<Transicion> historial) {

    public record Transicion(EstadoPedido estadoAnterior, EstadoPedido estado, String motivo, Instant fecha) {

        private static Transicion de(TransicionPedido t) {
            return new Transicion(t.getEstadoAnterior(), t.getEstado(), t.getMotivo(), t.getFecha());
        }
    }

    public static PedidoResponse de(Pedido p) {
        return de(p, null);
    }

    public static PedidoResponse de(DetallePedido detalle) {
        return de(detalle.pedido(), detalle.historial().stream().map(Transicion::de).toList());
    }

    private static PedidoResponse de(Pedido p, List<Transicion> historial) {
        return new PedidoResponse(p.getId(), p.getProductoId(), p.getCantidad(), p.getTotal(),
                p.getMedioPagoId(), p.getEstado(), p.getMotivo(), p.getCorrelationId(), p.getFecha(), historial);
    }
}
