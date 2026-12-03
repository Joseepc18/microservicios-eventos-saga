package ec.edu.upse.distribuidas.servicioproductos.mensajeria;

import com.rabbitmq.client.Channel;
import java.io.IOException;
import java.time.Duration;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ACK, reintentos y DLQ de una entrega (docs/diseno-eventos.md, sección 4). El consumidor usa
 * {@code ackMode = "MANUAL"} y aporta solo el efecto de negocio:
 *
 * <ol>
 *   <li>En una sola transacción se registra el {@code eventId} y se aplica el efecto (que guarda
 *       sus respuestas en el outbox).</li>
 *   <li>Después del commit, ACK. Un {@code eventId} repetido recibe ACK sin repetir el efecto.</li>
 *   <li>Fallo transitorio: copia en {@code <cola>.retry} con {@code x-intentos} y ACK del
 *       original. Si la copia no se puede publicar, el original vuelve a la cola tras una
 *       pausa.</li>
 *   <li>Fallo permanente o reintentos agotados: {@code nack} sin reencolar, que lo envía a la
 *       DLQ.</li>
 * </ol>
 */
@Component
public class AtencionEntregas {

    static final String CABECERA_INTENTOS = "x-intentos";
    static final int MAXIMO_REINTENTOS = 3;

    private static final Logger log = LoggerFactory.getLogger(AtencionEntregas.class);

    private final CodificadorSobre codificador;
    private final RegistroProcesados procesados;
    private final PublicadorConfirmado publicador;
    private final TransactionTemplate transaccion;
    private final Duration pausaSinReintento;

    public AtencionEntregas(CodificadorSobre codificador, RegistroProcesados procesados,
                            PublicadorConfirmado publicador, PlatformTransactionManager transacciones,
                            @Value("${saga.reintento.pausa-sin-publicar}") Duration pausaSinReintento) {
        this.codificador = codificador;
        this.procesados = procesados;
        this.publicador = publicador;
        this.pausaSinReintento = pausaSinReintento;
        // Transacción de escritura: el consumidor trabaja siempre contra el primario.
        this.transaccion = new TransactionTemplate(transacciones);
    }

    public void atender(Message entrega, Channel canal, String cola, Consumer<Sobre> efecto) throws IOException {
        long etiqueta = entrega.getMessageProperties().getDeliveryTag();
        Sobre sobre;
        try {
            sobre = codificador.decodificar(entrega.getBody());
        } catch (MensajeNoProcesableException e) {
            log.error("Mensaje mal formado en {}, va a la DLQ: {}", cola, e.getMessage());
            canal.basicNack(etiqueta, false, false);
            return;
        }

        try (TrazaMensaje traza = TrazaMensaje.de(sobre.correlationId(), sobre.eventId())) {
            try {
                aplicarUnaVez(sobre, efecto);
            } catch (MensajeNoProcesableException e) {
                log.error("Mensaje no procesable tipo={}, va a la DLQ: {}", sobre.tipo(), e.getMessage());
                canal.basicNack(etiqueta, false, false);
                return;
            } catch (RuntimeException e) {
                reintentar(entrega, canal, cola, sobre, e);
                return;
            }
            // La transacción ya se confirmó. Si este ACK se pierde, el broker reentrega el mensaje
            // y el registro lo descarta como duplicado.
            canal.basicAck(etiqueta, false);
        }
    }

    private void aplicarUnaVez(Sobre sobre, Consumer<Sobre> efecto) {
        Boolean nuevo = transaccion.execute(estado -> {
            if (!procesados.registrar(sobre)) {
                return false;
            }
            efecto.accept(sobre);
            return true;
        });
        if (Boolean.TRUE.equals(nuevo)) {
            log.info("Mensaje procesado tipo={}", sobre.tipo());
        } else {
            log.info("Mensaje duplicado tipo={}: se confirma sin repetir el efecto", sobre.tipo());
        }
    }

    private void reintentar(Message entrega, Channel canal, String cola, Sobre sobre, RuntimeException fallo)
            throws IOException {
        long etiqueta = entrega.getMessageProperties().getDeliveryTag();
        int previos = intentosPrevios(entrega);
        if (previos >= MAXIMO_REINTENTOS) {
            log.error("Reintentos agotados ({}) tipo={}, va a la DLQ", previos, sobre.tipo(), fallo);
            canal.basicNack(etiqueta, false, false);
            return;
        }
        log.warn("Fallo transitorio tipo={}, reintento {}/{}",
                sobre.tipo(), previos + 1, MAXIMO_REINTENTOS, fallo);
        try {
            publicador.publicar("", TopologiaSaga.colaReintento(cola), copia(entrega, previos + 1));
        } catch (RuntimeException e) {
            log.error("No se pudo publicar en la cola de reintento: el mensaje vuelve a {}", cola, e);
            pausar();
            canal.basicNack(etiqueta, false, true);
            return;
        }
        canal.basicAck(etiqueta, false);
    }

    /**
     * Sin copia no avanza {@code x-intentos} y el broker reentrega al instante: la pausa evita que el
     * mensaje gire sin freno mientras no se pueda publicar.
     */
    private void pausar() {
        try {
            Thread.sleep(pausaSinReintento.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int intentosPrevios(Message entrega) {
        Object valor = entrega.getMessageProperties().getHeader(CABECERA_INTENTOS);
        return valor instanceof Number numero ? numero.intValue() : 0;
    }

    /** Mismo cuerpo (y por tanto mismo {@code eventId}), persistente y con el contador al día. */
    private static Message copia(Message original, int intentos) {
        return MessageBuilder.withBody(original.getBody())
                .setContentType(original.getMessageProperties().getContentType())
                .setMessageId(original.getMessageProperties().getMessageId())
                // Hay que fijarlo: el modo de entrega de un mensaje recibido no pasa a la copia.
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setHeader(CABECERA_INTENTOS, intentos)
                .build();
    }
}
