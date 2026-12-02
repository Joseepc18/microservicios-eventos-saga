package ec.edu.upse.distribuidas.serviciopedidos.saga;

import ec.edu.upse.distribuidas.serviciopedidos.dominio.EstadoPedido;
import ec.edu.upse.distribuidas.serviciopedidos.dominio.Pedido;
import ec.edu.upse.distribuidas.serviciopedidos.dominio.TransicionPedido;
import ec.edu.upse.distribuidas.serviciopedidos.mensajeria.CodificadorSobre;
import ec.edu.upse.distribuidas.serviciopedidos.mensajeria.MensajeNoProcesableException;
import ec.edu.upse.distribuidas.serviciopedidos.mensajeria.Outbox;
import ec.edu.upse.distribuidas.serviciopedidos.mensajeria.Sobre;
import ec.edu.upse.distribuidas.serviciopedidos.mensajeria.TrazaMensaje;
import ec.edu.upse.distribuidas.serviciopedidos.repositorio.PedidoRepository;
import ec.edu.upse.distribuidas.serviciopedidos.repositorio.TransicionPedidoRepository;
import java.util.Map;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Orquestador de la Saga: el único punto que decide cómo avanza o se compensa un pedido.
 *
 * <p>Cada paso cambia el estado, lo anota en el historial y deja el siguiente comando en el outbox,
 * todo en la misma transacción. Nada se publica desde aquí: de eso se encarga el despachador.
 */
@Service
public class SagaPedidos {

    private static final int LARGO_MAXIMO_MOTIVO = 255;

    private static final Logger log = LoggerFactory.getLogger(SagaPedidos.class);

    private final PedidoRepository pedidos;
    private final TransicionPedidoRepository historial;
    private final Outbox outbox;
    private final CodificadorSobre codificador;

    public SagaPedidos(PedidoRepository pedidos, TransicionPedidoRepository historial, Outbox outbox,
                       CodificadorSobre codificador) {
        this.pedidos = pedidos;
        this.historial = historial;
        this.outbox = outbox;
        this.codificador = codificador;
    }

    /** Guarda el pedido {@code PENDIENTE} y pide la reserva de inventario. */
    @Transactional
    public Pedido iniciar(Pedido nuevo) {
        try (TrazaMensaje traza = TrazaMensaje.de(nuevo.getCorrelationId())) {
            Pedido pedido = pedidos.save(nuevo);
            historial.save(new TransicionPedido(pedido.getId(), null, pedido.getEstado(), null));
            enviar(pedido, TiposMensaje.RESERVAR_INVENTARIO, Map.of(
                    "pedidoId", pedido.getId(),
                    "productoId", pedido.getProductoId(),
                    "cantidad", pedido.getCantidad()));
            log.info("Pedido {} creado: productoId={} cantidad={} total={}",
                    pedido.getId(), pedido.getProductoId(), pedido.getCantidad(), pedido.getTotal());
            return pedido;
        }
    }

    /**
     * Aplica un evento recibido. Exige la transacción en la que el consumidor registra el
     * {@code eventId}, para que un evento repetido no cambie nada dos veces.
     *
     * <p>Un rechazo (sin stock, sin saldo) no es un fallo: es un paso más de la Saga.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void aplicar(Sobre evento) {
        switch (evento.tipo()) {
            case TiposMensaje.INVENTARIO_RESERVADO -> avanzar(evento,
                    EstadoPedido.PENDIENTE, EstadoPedido.INVENTARIO_RESERVADO, null, this::pedirCobro);
            case TiposMensaje.INVENTARIO_RECHAZADO -> avanzar(evento,
                    EstadoPedido.PENDIENTE, EstadoPedido.RECHAZADO,
                    evento.texto("motivo", "Inventario rechazado"), null);
            case TiposMensaje.PAGO_APROBADO -> avanzar(evento,
                    EstadoPedido.INVENTARIO_RESERVADO, EstadoPedido.CONFIRMADO, null, null);
            case TiposMensaje.PAGO_RECHAZADO -> avanzar(evento,
                    EstadoPedido.INVENTARIO_RESERVADO, EstadoPedido.COMPENSANDO,
                    evento.texto("motivo", "Cobro rechazado"), this::pedirLiberacion);
            case TiposMensaje.INVENTARIO_LIBERADO -> avanzar(evento,
                    EstadoPedido.COMPENSANDO, EstadoPedido.RECHAZADO, null, null);
            default -> throw new MensajeNoProcesableException("Tipo de mensaje desconocido: " + evento.tipo());
        }
    }

    /**
     * Transición condicional. Si el pedido ya no está en {@code esperado}, el evento llegó tarde o
     * no corresponde: se ignora (y se confirma), porque reintentarlo no cambiaría el resultado.
     *
     * @param motivo    motivo nuevo, o {@code null} para conservar el que tenga el pedido
     * @param siguiente comando que sigue a la transición, o {@code null} si no hay
     */
    private void avanzar(Sobre evento, EstadoPedido esperado, EstadoPedido nuevo, String motivo,
                         Consumer<Pedido> siguiente) {
        long id = evento.entero("pedidoId");
        Pedido pedido = pedidos.findById(id)
                .orElseThrow(() -> new MensajeNoProcesableException("No existe el pedido " + id));
        String recortado = recortar(motivo);
        if (pedidos.cambiarEstado(id, esperado, nuevo, recortado != null ? recortado : pedido.getMotivo()) == 0) {
            log.warn("Pedido {}: se ignora {} porque está {} y se esperaba {}",
                    id, evento.tipo(), pedido.getEstado(), esperado);
            return;
        }
        historial.save(new TransicionPedido(id, esperado, nuevo, recortado));
        if (siguiente != null) {
            siguiente.accept(pedido);
        }
        log.info("Pedido {}: {} -> {}", id, esperado, nuevo);
    }

    private void pedirCobro(Pedido pedido) {
        enviar(pedido, TiposMensaje.PROCESAR_PAGO, Map.of(
                "pedidoId", pedido.getId(),
                "medioPagoId", pedido.getMedioPagoId(),
                // En centavos, para no representar dinero con coma flotante.
                "montoCentavos", pedido.getTotal().movePointRight(2).longValueExact()));
    }

    private void pedirLiberacion(Pedido pedido) {
        enviar(pedido, TiposMensaje.LIBERAR_INVENTARIO, Map.of("pedidoId", pedido.getId()));
    }

    private void enviar(Pedido pedido, String tipo, Map<String, ?> datos) {
        outbox.guardar(codificador.nuevo(tipo, pedido.getCorrelationId(), datos));
    }

    private static String recortar(String motivo) {
        return motivo == null || motivo.length() <= LARGO_MAXIMO_MOTIVO
                ? motivo : motivo.substring(0, LARGO_MAXIMO_MOTIVO);
    }
}
