package ec.edu.upse.distribuidas.servicioproductos.mensajeria;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.AmqpTimeoutException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Publica y espera la confirmación del broker. Requiere {@code publisher-confirm-type: correlated},
 * {@code publisher-returns} y {@code mandatory} (ver application.yml).
 */
@Component
public class PublicadorConfirmado {

    private final RabbitTemplate rabbit;
    private final Duration espera;

    public PublicadorConfirmado(RabbitTemplate rabbit,
                                @Value("${saga.outbox.espera-confirmacion}") Duration espera) {
        this.rabbit = rabbit;
        this.espera = espera;
    }

    /** Mensaje JSON persistente, identificado por su {@code eventId}. */
    public static Message mensaje(String json, String eventId) {
        return MessageBuilder.withBody(json.getBytes(StandardCharsets.UTF_8))
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setMessageId(eventId)
                .build();
    }

    /**
     * Devuelve el control solo cuando el broker aceptó el mensaje y lo enrutó a alguna cola.
     *
     * @throws PublicacionRechazadaException si el broker lo rechazó o no tenía ruta
     * @throws AmqpException si no se pudo hablar con el broker o no confirmó a tiempo
     */
    public void publicar(String exchange, String routingKey, Message mensaje) {
        CorrelationData correlacion = new CorrelationData(UUID.randomUUID().toString());
        rabbit.send(exchange, routingKey, mensaje, correlacion);

        CorrelationData.Confirm confirmacion = esperar(correlacion);
        if (!confirmacion.isAck()) {
            throw new PublicacionRechazadaException("El broker rechazó el mensaje: " + confirmacion.getReason());
        }
        // Un mensaje sin ruta también se confirma: el broker lo devuelve antes de confirmarlo.
        if (correlacion.getReturned() != null) {
            throw new PublicacionRechazadaException("Ninguna cola recibe la routing key " + routingKey);
        }
    }

    private CorrelationData.Confirm esperar(CorrelationData correlacion) {
        try {
            return correlacion.getFuture().get(espera.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new AmqpTimeoutException("El broker no confirmó la publicación a tiempo", e);
        } catch (ExecutionException e) {
            throw new AmqpException("Falló la confirmación de la publicación", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AmqpException("Publicación interrumpida", e);
        }
    }
}
