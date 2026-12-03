package ec.edu.upse.distribuidas.servicioproductos.mensajeria;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpTimeoutException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

class PublicadorConfirmadoTests {

    private final RabbitTemplate rabbit = mock(RabbitTemplate.class);
    private final PublicadorConfirmado publicador = new PublicadorConfirmado(rabbit, Duration.ofMillis(100));
    private final Message mensaje = PublicadorConfirmado.mensaje("{}", "id-1");

    @Test
    void terminaBienCuandoElBrokerConfirma() {
        alPublicar(correlacion -> correlacion.getFuture().complete(new CorrelationData.Confirm(true, null)));

        assertThatCode(this::publicar).doesNotThrowAnyException();
    }

    @Test
    void unRechazoDelBrokerEsUnError() {
        alPublicar(correlacion -> correlacion.getFuture().complete(new CorrelationData.Confirm(false, "lleno")));

        assertThatThrownBy(this::publicar).isInstanceOf(PublicacionRechazadaException.class);
    }

    @Test
    void unMensajeDevueltoPorNoTenerRutaEsUnErrorAunqueSeConfirme() {
        alPublicar(correlacion -> {
            correlacion.setReturned(new ReturnedMessage(mensaje, 312, "NO_ROUTE", "saga.exchange", "x"));
            correlacion.getFuture().complete(new CorrelationData.Confirm(true, null));
        });

        assertThatThrownBy(this::publicar).isInstanceOf(PublicacionRechazadaException.class);
    }

    @Test
    void sinConfirmacionATiempoEsUnError() {
        assertThatThrownBy(this::publicar).isInstanceOf(AmqpTimeoutException.class);
    }

    private void publicar() {
        publicador.publicar("saga.exchange", "x", mensaje);
    }

    private void alPublicar(Consumer<CorrelationData> respuesta) {
        doAnswer(llamada -> {
            respuesta.accept(llamada.getArgument(3));
            return null;
        }).when(rabbit).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    }
}
