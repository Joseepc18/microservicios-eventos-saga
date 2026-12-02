package ec.edu.upse.distribuidas.serviciopedidos.mensajeria;

import java.util.UUID;
import org.slf4j.MDC;

/**
 * Deja el {@code correlationId} y el {@code eventId} en el MDC para que aparezcan en cada línea de
 * log mientras se trata un mensaje (ver {@code logging.pattern.level} en application.yml).
 */
public final class TrazaMensaje implements AutoCloseable {

    public static final String MDC_KEY = "mensaje";

    private final String anterior;

    private TrazaMensaje(String valor) {
        this.anterior = MDC.get(MDC_KEY);
        MDC.put(MDC_KEY, valor);
    }

    /** Para lo que ocurre antes de que exista un mensaje, como crear el pedido. */
    public static TrazaMensaje de(UUID correlationId) {
        return new TrazaMensaje(" [correlationId=" + correlationId + "]");
    }

    public static TrazaMensaje de(UUID correlationId, UUID eventId) {
        return new TrazaMensaje(" [correlationId=" + correlationId + " eventId=" + eventId + "]");
    }

    @Override
    public void close() {
        if (anterior == null) {
            MDC.remove(MDC_KEY);
        } else {
            MDC.put(MDC_KEY, anterior);
        }
    }
}
