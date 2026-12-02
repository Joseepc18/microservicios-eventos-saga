package ec.edu.upse.distribuidas.serviciopedidos.servicio;

import ec.edu.upse.distribuidas.serviciopedidos.dominio.Pedido;
import ec.edu.upse.distribuidas.serviciopedidos.dominio.TransicionPedido;
import java.util.List;

/** Un pedido con su historial, leídos en la misma transacción (y por tanto del mismo nodo). */
public record DetallePedido(Pedido pedido, List<TransicionPedido> historial) {
}
