package ec.edu.upse.distribuidas.serviciopedidos.repositorio;

import ec.edu.upse.distribuidas.serviciopedidos.dominio.TransicionPedido;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TransicionPedidoRepository extends JpaRepository<TransicionPedido, Long> {

    /** Historial de un pedido, en el orden en que ocurrió. */
    List<TransicionPedido> findByPedidoIdOrderById(Long pedidoId);
}
