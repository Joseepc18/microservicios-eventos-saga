package ec.edu.upse.distribuidas.serviciopedidos.servicio;

import ec.edu.upse.distribuidas.persistencerouting.ReadFromPrimary;
import ec.edu.upse.distribuidas.serviciopedidos.cliente.ProductoDto;
import ec.edu.upse.distribuidas.serviciopedidos.cliente.ProductosClient;
import ec.edu.upse.distribuidas.serviciopedidos.dominio.Pedido;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.PedidoNoEncontradoException;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.TotalFueraDeRangoException;
import ec.edu.upse.distribuidas.serviciopedidos.repositorio.PedidoRepository;
import ec.edu.upse.distribuidas.serviciopedidos.repositorio.TransicionPedidoRepository;
import ec.edu.upse.distribuidas.serviciopedidos.saga.SagaPedidos;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PedidoService {

    /** Mayor total que admite la columna {@code pedido.total}, {@code NUMERIC(14,2)}. */
    private static final BigDecimal TOTAL_MAXIMO = new BigDecimal("999999999999.99");

    private final PedidoRepository repositorio;
    private final TransicionPedidoRepository historial;
    private final ProductosClient productos;
    private final SagaPedidos saga;

    public PedidoService(PedidoRepository repositorio, TransicionPedidoRepository historial,
                         ProductosClient productos, SagaPedidos saga) {
        this.repositorio = repositorio;
        this.historial = historial;
        this.productos = productos;
        this.saga = saga;
    }

    /**
     * Crea un pedido: consulta el precio por REST e inicia la Saga. El stock no se valida aquí: lo
     * decide servicio-productos al reservar.
     *
     * <p>Este método no abre una transacción, para no mantener una conexión de base de datos durante
     * la llamada HTTP; la transacción es la de {@link SagaPedidos#iniciar}.
     */
    public Pedido crear(Long productoId, int cantidad, String medioPagoId) {
        ProductoDto producto = productos.obtener(productoId);
        BigDecimal total = producto.precio().multiply(BigDecimal.valueOf(cantidad));
        if (total.compareTo(TOTAL_MAXIMO) > 0) {
            throw new TotalFueraDeRangoException(TOTAL_MAXIMO);
        }
        return saga.iniciar(new Pedido(productoId, cantidad, total, medioPagoId));
    }

    /**
     * Lectura ordinaria: se atiende en una réplica. Acepta consistencia eventual: un pedido creado
     * hace un instante podría no estar todavía en la réplica (404). Para leer lo recién escrito,
     * {@link #obtenerDesdePrimario}.
     */
    @Transactional(readOnly = true)
    public DetallePedido obtener(Long id) {
        return buscar(id);
    }

    /**
     * Lectura crítica: se atiende desde el primario aunque sea de solo lectura, porque debe ver una
     * escritura anterior (por ejemplo, consultar el pedido justo después de crearlo). Es la que usa
     * {@code GET /pedidos/{id}?consistencia=fuerte}.
     */
    @ReadFromPrimary
    @Transactional(readOnly = true)
    public DetallePedido obtenerDesdePrimario(Long id) {
        return buscar(id);
    }

    @Transactional(readOnly = true)
    public List<Pedido> listar() {
        return repositorio.findAll();
    }

    private DetallePedido buscar(Long id) {
        Pedido pedido = repositorio.findById(id).orElseThrow(() -> new PedidoNoEncontradoException(id));
        return new DetallePedido(pedido, historial.findByPedidoIdOrderById(id));
    }
}
