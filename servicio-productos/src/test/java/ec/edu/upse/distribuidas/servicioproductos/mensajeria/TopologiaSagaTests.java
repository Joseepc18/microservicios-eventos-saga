package ec.edu.upse.distribuidas.servicioproductos.mensajeria;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Exchange;
import org.springframework.amqp.core.Queue;

/**
 * Los argumentos deben ser exactos: pedidos (Java), productos (Java) y pagos (Go) declaran las
 * mismas colas y RabbitMQ rechaza la declaración si difieren.
 */
class TopologiaSagaTests {

    private final Declarables topologia = new TopologiaSaga().topologia();

    @Test
    void declaraElExchangePrincipalYElDeDescartes() {
        assertThat(topologia.getDeclarablesByType(Exchange.class))
                .extracting(Exchange::getName, Exchange::getType, Exchange::isDurable)
                .containsExactlyInAnyOrder(
                        tuple("saga.exchange", "topic", true),
                        tuple("saga.dlx", "direct", true));
    }

    @Test
    void cadaColaTieneSuReintentoYSuDlqConLosArgumentosDelDiseno() {
        assertThat(topologia.getDeclarablesByType(Queue.class)).hasSize(9)
                .allMatch(Queue::isDurable)
                .noneMatch(Queue::isExclusive)
                .noneMatch(Queue::isAutoDelete);

        for (String nombre : new String[] {"inventario.comandos", "pagos.comandos", "pedidos.eventos"}) {
            assertThat(argumentos(nombre)).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "x-dead-letter-exchange", "saga.dlx",
                    "x-dead-letter-routing-key", nombre));
            assertThat(argumentos(nombre + ".retry")).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "x-message-ttl", 5000,
                    "x-dead-letter-exchange", "",
                    "x-dead-letter-routing-key", nombre));
            assertThat(argumentos(nombre + ".dlq")).isEmpty();
        }
    }

    @Test
    void enlazaCadaColaConSusRoutingKeys() {
        assertThat(topologia.getDeclarablesByType(Binding.class))
                .extracting(Binding::getExchange, Binding::getDestination, Binding::getRoutingKey)
                .containsExactlyInAnyOrder(
                        tuple("saga.exchange", "inventario.comandos", "inventario.comando.*"),
                        tuple("saga.exchange", "pagos.comandos", "pago.comando.*"),
                        tuple("saga.exchange", "pedidos.eventos", "inventario.evento.*"),
                        tuple("saga.exchange", "pedidos.eventos", "pago.evento.*"),
                        tuple("saga.dlx", "inventario.comandos.dlq", "inventario.comandos"),
                        tuple("saga.dlx", "pagos.comandos.dlq", "pagos.comandos"),
                        tuple("saga.dlx", "pedidos.eventos.dlq", "pedidos.eventos"));
    }

    private Map<String, Object> argumentos(String cola) {
        return topologia.getDeclarablesByType(Queue.class).stream()
                .filter(q -> q.getName().equals(cola))
                .findFirst().orElseThrow()
                .getArguments();
    }
}
