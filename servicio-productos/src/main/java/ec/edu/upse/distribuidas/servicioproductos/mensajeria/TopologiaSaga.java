package ec.edu.upse.distribuidas.servicioproductos.mensajeria;

import java.util.ArrayList;
import java.util.List;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarable;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Topología de la Saga (docs/diseno-eventos.md, sección 4).
 *
 * <p>Los tres servicios declaran la topología <b>completa</b> y con los <b>mismos argumentos</b>:
 * así las colas existen aunque su consumidor todavía no haya arrancado, y RabbitMQ rechaza una
 * declaración cuyos argumentos difieran de los de la cola ya creada.
 *
 * <p>Cada cola de trabajo tiene además {@code <cola>.retry} (sin consumidores: al vencer su TTL
 * devuelve el mensaje a la cola) y {@code <cola>.dlq} (mensajes descartados).
 */
@Configuration
public class TopologiaSaga {

    public static final String EXCHANGE = "saga.exchange";
    public static final String EXCHANGE_DLX = "saga.dlx";

    public static final String COLA_INVENTARIO = "inventario.comandos";
    public static final String COLA_PAGOS = "pagos.comandos";
    public static final String COLA_PEDIDOS = "pedidos.eventos";

    public static final int RETARDO_REINTENTO_MS = 5000;

    public static String colaReintento(String cola) {
        return cola + ".retry";
    }

    public static String colaDlq(String cola) {
        return cola + ".dlq";
    }

    /** RabbitAdmin declara estos elementos cada vez que se abre una conexión con el broker. */
    @Bean
    Declarables topologia() {
        TopicExchange principal = new TopicExchange(EXCHANGE, true, false);
        DirectExchange descartes = new DirectExchange(EXCHANGE_DLX, true, false);
        List<Declarable> elementos = new ArrayList<>(List.of(principal, descartes));
        agregarCola(elementos, principal, descartes, COLA_INVENTARIO, "inventario.comando.*");
        agregarCola(elementos, principal, descartes, COLA_PAGOS, "pago.comando.*");
        agregarCola(elementos, principal, descartes, COLA_PEDIDOS, "inventario.evento.*", "pago.evento.*");
        return new Declarables(elementos);
    }

    private static void agregarCola(List<Declarable> elementos, TopicExchange principal,
                                    DirectExchange descartes, String nombre, String... patrones) {
        Queue cola = QueueBuilder.durable(nombre)
                .deadLetterExchange(EXCHANGE_DLX)
                .deadLetterRoutingKey(nombre)
                .build();
        // Vence a los 5 s y vuelve a la cola de trabajo por el exchange por defecto ("").
        Queue reintento = QueueBuilder.durable(colaReintento(nombre))
                .ttl(RETARDO_REINTENTO_MS)
                .deadLetterExchange("")
                .deadLetterRoutingKey(nombre)
                .build();
        Queue dlq = QueueBuilder.durable(colaDlq(nombre)).build();

        elementos.add(cola);
        elementos.add(reintento);
        elementos.add(dlq);
        for (String patron : patrones) {
            elementos.add(BindingBuilder.bind(cola).to(principal).with(patron));
        }
        elementos.add(BindingBuilder.bind(dlq).to(descartes).with(nombre));
    }
}
