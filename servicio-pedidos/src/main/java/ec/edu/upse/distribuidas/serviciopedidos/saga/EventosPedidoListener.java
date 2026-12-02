package ec.edu.upse.distribuidas.serviciopedidos.saga;

import com.rabbitmq.client.Channel;
import ec.edu.upse.distribuidas.serviciopedidos.mensajeria.AtencionEntregas;
import ec.edu.upse.distribuidas.serviciopedidos.mensajeria.TopologiaSaga;
import java.io.IOException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/** Consumidor de {@code pedidos.eventos}: las respuestas de productos y pagos. */
@Component
public class EventosPedidoListener {

    private final AtencionEntregas entregas;
    private final SagaPedidos saga;

    public EventosPedidoListener(AtencionEntregas entregas, SagaPedidos saga) {
        this.entregas = entregas;
        this.saga = saga;
    }

    @RabbitListener(queues = TopologiaSaga.COLA_PEDIDOS, ackMode = "MANUAL")
    public void recibir(Message mensaje, Channel canal) throws IOException {
        entregas.atender(mensaje, canal, TopologiaSaga.COLA_PEDIDOS, saga::aplicar);
    }
}
