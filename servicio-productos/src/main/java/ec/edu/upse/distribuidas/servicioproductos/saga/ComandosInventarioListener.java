package ec.edu.upse.distribuidas.servicioproductos.saga;

import com.rabbitmq.client.Channel;
import ec.edu.upse.distribuidas.servicioproductos.mensajeria.AtencionEntregas;
import ec.edu.upse.distribuidas.servicioproductos.mensajeria.TopologiaSaga;
import java.io.IOException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/** Consumidor de {@code inventario.comandos}: reservas y liberaciones pedidas por la Saga. */
@Component
public class ComandosInventarioListener {

    private final AtencionEntregas entregas;
    private final SagaInventario saga;

    public ComandosInventarioListener(AtencionEntregas entregas, SagaInventario saga) {
        this.entregas = entregas;
        this.saga = saga;
    }

    @RabbitListener(queues = TopologiaSaga.COLA_INVENTARIO, ackMode = "MANUAL")
    public void recibir(Message mensaje, Channel canal) throws IOException {
        entregas.atender(mensaje, canal, TopologiaSaga.COLA_INVENTARIO, saga::aplicar);
    }
}
