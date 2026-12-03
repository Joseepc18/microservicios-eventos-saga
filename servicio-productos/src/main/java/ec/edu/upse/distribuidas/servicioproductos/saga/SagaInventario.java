package ec.edu.upse.distribuidas.servicioproductos.saga;

import ec.edu.upse.distribuidas.servicioproductos.mensajeria.CodificadorSobre;
import ec.edu.upse.distribuidas.servicioproductos.mensajeria.MensajeNoProcesableException;
import ec.edu.upse.distribuidas.servicioproductos.mensajeria.Outbox;
import ec.edu.upse.distribuidas.servicioproductos.mensajeria.Sobre;
import ec.edu.upse.distribuidas.servicioproductos.repositorio.ProductoRepository;
import ec.edu.upse.distribuidas.servicioproductos.repositorio.ReservaInventarioRepository;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Participante de inventario en la Saga: atiende reservas y liberaciones y deja los eventos de
 * respuesta en el outbox dentro de la misma transacción.
 */
@Service
public class SagaInventario {

    private static final Logger log = LoggerFactory.getLogger(SagaInventario.class);

    private final ProductoRepository productos;
    private final ReservaInventarioRepository reservas;
    private final Outbox outbox;
    private final CodificadorSobre codificador;

    public SagaInventario(ProductoRepository productos, ReservaInventarioRepository reservas,
                          Outbox outbox, CodificadorSobre codificador) {
        this.productos = productos;
        this.reservas = reservas;
        this.outbox = outbox;
        this.codificador = codificador;
    }

    /**
     * Aplica un comando de inventario. Exige la transacción en la que el consumidor registra el
     * {@code eventId}, para que un comando repetido no descuente ni reponga stock dos veces.
     *
     * <p>Un rechazo por falta de stock o producto inexistente no es un fallo: publica
     * {@code inventario.evento.rechazado} y se confirma el mensaje.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void aplicar(Sobre comando) {
        switch (comando.tipo()) {
            case TiposMensaje.RESERVAR_INVENTARIO -> reservar(comando);
            case TiposMensaje.LIBERAR_INVENTARIO -> liberar(comando);
            default -> throw new MensajeNoProcesableException("Tipo de mensaje desconocido: " + comando.tipo());
        }
    }

    private void reservar(Sobre comando) {
        long pedidoId = comando.enteroPositivo("pedidoId");
        long productoId = comando.enteroPositivo("productoId");
        int cantidad = comando.cantidadPositiva("cantidad");

        if (reservas.buscarPorPedido(pedidoId).isPresent()) {
            log.warn("Pedido {}: ya existe una reserva, se ignora el comando duplicado", pedidoId);
            return;
        }

        if (productos.descontarStock(productoId, cantidad) == 0) {
            if (reservas.buscarPorPedido(pedidoId).isPresent()) {
                log.warn("Pedido {}: reserva concurrente detectada, se ignora el comando duplicado", pedidoId);
                return;
            }
            String motivo = productos.existsById(productoId)
                    ? "Stock insuficiente para el producto " + productoId + " (solicitado: " + cantidad + ")"
                    : "No existe el producto " + productoId;
            enviar(comando, TiposMensaje.INVENTARIO_RECHAZADO, Map.of(
                    "pedidoId", pedidoId,
                    "motivo", motivo));
            log.info("Pedido {}: reserva rechazada ({})", pedidoId, motivo);
            return;
        }

        if (!reservas.registrar(pedidoId, productoId, cantidad)) {
            // Otra instancia registró la reserva para el mismo pedido en paralelo con otro eventId:
            // revertimos el descuento dentro de esta misma transacción para no alterar el stock.
            productos.reponerStock(productoId, cantidad);
            log.warn("Pedido {}: reserva concurrente detectada, se revierte el descuento", pedidoId);
            return;
        }

        enviar(comando, TiposMensaje.INVENTARIO_RESERVADO, Map.of("pedidoId", pedidoId));
        log.info("Pedido {}: reservadas {} unidades del producto {}", pedidoId, cantidad, productoId);
    }

    private void liberar(Sobre comando) {
        long pedidoId = comando.enteroPositivo("pedidoId");
        ReservaInventarioRepository.Reserva reserva = reservas.buscarPorPedido(pedidoId)
                .orElseThrow(() -> new MensajeNoProcesableException(
                        "No existe una reserva para el pedido " + pedidoId));

        if (!reservas.marcarLiberada(pedidoId)) {
            log.warn("Pedido {}: la reserva ya estaba liberada, se ignora", pedidoId);
            return;
        }

        productos.reponerStock(reserva.productoId(), reserva.cantidad());
        enviar(comando, TiposMensaje.INVENTARIO_LIBERADO, Map.of("pedidoId", pedidoId));
        log.info("Pedido {}: liberadas {} unidades del producto {}",
                pedidoId, reserva.cantidad(), reserva.productoId());
    }

    private void enviar(Sobre origen, String tipo, Map<String, ?> datos) {
        outbox.guardar(codificador.nuevo(tipo, origen.correlationId(), datos));
    }
}
