package ec.edu.upse.distribuidas.servicioproductos.mensajeria;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Publica los mensajes pendientes del outbox y los marca como enviados <b>solo</b> tras la
 * confirmación del broker. Si el proceso cae entre publicar y marcar, el mensaje sale otra vez con
 * el mismo {@code eventId} y el consumidor lo descarta.
 */
@Component
public class DespachadorOutbox {

    private static final Logger log = LoggerFactory.getLogger(DespachadorOutbox.class);

    private final Outbox outbox;
    private final PublicadorConfirmado publicador;
    private final int lote;

    public DespachadorOutbox(Outbox outbox, PublicadorConfirmado publicador,
                             @Value("${saga.outbox.lote}") int lote) {
        this.outbox = outbox;
        this.publicador = publicador;
        this.lote = lote;
    }

    /**
     * Una pasada. Es una transacción de escritura (va al primario) que mantiene bloqueadas las
     * filas que está publicando.
     */
    @Transactional
    public void despachar() {
        for (Outbox.Pendiente pendiente : outbox.bloquearPendientes(lote)) {
            try (TrazaMensaje traza = TrazaMensaje.de(pendiente.correlationId(), pendiente.eventId())) {
                if (!publicar(pendiente)) {
                    return;
                }
            }
        }
    }

    /** @return {@code false} si el broker no responde y no tiene sentido seguir con el lote */
    private boolean publicar(Outbox.Pendiente pendiente) {
        try {
            publicador.publicar(TopologiaSaga.EXCHANGE, pendiente.tipo(),
                    PublicadorConfirmado.mensaje(pendiente.cuerpo(), pendiente.eventId().toString()));
        } catch (PublicacionRechazadaException e) {
            log.warn("Outbox: tipo={} sigue pendiente: {}", pendiente.tipo(), e.getMessage());
            return true;
        } catch (AmqpException e) {
            log.warn("Outbox: tipo={} sigue pendiente, el broker no responde: {}",
                    pendiente.tipo(), e.getMessage());
            return false;
        }
        outbox.marcarEnviado(pendiente.id());
        log.info("Outbox: publicado tipo={}", pendiente.tipo());
        return true;
    }
}
