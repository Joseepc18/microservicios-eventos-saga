package ec.edu.upse.distribuidas.serviciopedidos.servicio;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ec.edu.upse.distribuidas.serviciopedidos.cliente.PagosClient;
import ec.edu.upse.distribuidas.serviciopedidos.cliente.ProductoDto;
import ec.edu.upse.distribuidas.serviciopedidos.cliente.ProductosClient;
import ec.edu.upse.distribuidas.serviciopedidos.dominio.EstadoPedido;
import ec.edu.upse.distribuidas.serviciopedidos.dominio.Pedido;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.MedioPagoNoValidoException;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.PedidoNoEncontradoException;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.ProductoNoEncontradoException;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.ServicioPagosNoDisponibleException;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.ServicioProductosNoDisponibleException;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.TotalFueraDeRangoException;
import ec.edu.upse.distribuidas.serviciopedidos.mensajeria.CodificadorSobre;
import ec.edu.upse.distribuidas.serviciopedidos.repositorio.PedidoRepository;
import ec.edu.upse.distribuidas.serviciopedidos.repositorio.TransicionPedidoRepository;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Migraciones de Flyway reales sobre H2; servicio-productos y servicio-pagos simulados. Sin RabbitMQ. */
@SpringBootTest
@ExtendWith(OutputCaptureExtension.class)
class PedidoServiceTests {

    @Autowired
    private PedidoService servicio;

    @Autowired
    private PedidoRepository repositorio;

    @Autowired
    private TransicionPedidoRepository historial;

    @MockitoBean
    private ProductosClient productos;

    @MockitoBean
    private PagosClient pagos;

    @MockitoSpyBean
    private CodificadorSobre codificador;

    @Autowired
    private JdbcClient jdbc;

    @BeforeEach
    void limpiar() {
        jdbc.sql("DELETE FROM outbox").update();
        historial.deleteAll();
        repositorio.deleteAll();
        when(productos.obtener(1L)).thenReturn(new ProductoDto(1L, "Mouse", new BigDecimal("12.50")));
    }

    @Test
    void crearCalculaElTotalYGuardaElPedidoPendiente() {
        Pedido pedido = servicio.crear(1L, 4, "mp-1");

        assertThat(pedido.getTotal()).isEqualByComparingTo("50.00");
        assertThat(pedido.getEstado()).isEqualTo(EstadoPedido.PENDIENTE);
        assertThat(pedido.getMedioPagoId()).isEqualTo("mp-1");
        assertThat(pedido.getCorrelationId()).isNotNull();
        assertThat(repositorio.count()).isEqualTo(1);
    }

    @Test
    void siNoSePuedeGuardarElComandoTampocoSeGuardaElPedido() {
        // Falla al preparar el comando, ya con el pedido insertado en la transacción.
        doThrow(new IllegalStateException("sin comando")).when(codificador).nuevo(any(), any(), any());

        assertThatThrownBy(() -> servicio.crear(1L, 1, "mp-1")).isInstanceOf(IllegalStateException.class);

        assertThat(repositorio.count()).isZero();
        assertThat(historial.count()).isZero();
    }

    @Test
    void elTotalMasAltoQueCabeSeAcepta() {
        when(productos.obtener(2L)).thenReturn(new ProductoDto(2L, "Caro", new BigDecimal("9999999999.99")));

        Pedido pedido = servicio.crear(2L, 100, "mp-1");

        assertThat(pedido.getTotal()).isEqualByComparingTo("999999999999.00");
    }

    @Test
    void unTotalQueNoCabeSeRechazaSinGuardarNada() {
        when(productos.obtener(2L)).thenReturn(new ProductoDto(2L, "Caro", new BigDecimal("9999999999.99")));

        assertThatThrownBy(() -> servicio.crear(2L, 101, "mp-1")).isInstanceOf(TotalFueraDeRangoException.class);

        assertThat(repositorio.count()).isZero();
        verifyNoInteractions(pagos);
    }

    @Test
    void validaElMedioDePagoEnCentavosSinTransaccionYConElCorrelationIdDelPedido() {
        List<Object> alValidar = new ArrayList<>();
        doAnswer(llamada -> {
            alValidar.add(TransactionSynchronizationManager.isActualTransactionActive());
            alValidar.add(repositorio.count());
            alValidar.add(llamada.getArgument(2));
            return null;
        }).when(pagos).validar(any(), anyLong(), any());

        Pedido pedido = servicio.crear(1L, 4, "mp-1");

        verify(pagos).validar("mp-1", 5_000L, pedido.getCorrelationId());
        // Sin transacción abierta, con el pedido aún sin guardar y con su mismo correlationId.
        assertThat(alValidar).containsExactly(false, 0L, pedido.getCorrelationId());
    }

    @Test
    void unMedioDePagoNoValidoNoGuardaNiElPedidoNiElComando() {
        doThrow(new MedioPagoNoValidoException("el medio de pago no existe"))
                .when(pagos).validar(any(), anyLong(), any());

        assertThatThrownBy(() -> servicio.crear(1L, 1, "mp-1")).isInstanceOf(MedioPagoNoValidoException.class);

        verificarQueNoSeGuardoNada();
    }

    @Test
    void servicioDePagosCaidoNoGuardaNiElPedidoNiElComando() {
        doThrow(new ServicioPagosNoDisponibleException("sin conexión", null))
                .when(pagos).validar(any(), anyLong(), any());

        assertThatThrownBy(() -> servicio.crear(1L, 1, "mp-1"))
                .isInstanceOf(ServicioPagosNoDisponibleException.class);

        verificarQueNoSeGuardoNada();
    }

    private void verificarQueNoSeGuardoNada() {
        assertThat(repositorio.count()).isZero();
        assertThat(historial.count()).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM outbox").query(Long.class).single()).isZero();
    }

    @Test
    void productoInexistenteNoGuardaNada() {
        when(productos.obtener(9L)).thenThrow(new ProductoNoEncontradoException(9L));

        assertThatThrownBy(() -> servicio.crear(9L, 1, "mp-1")).isInstanceOf(ProductoNoEncontradoException.class);

        assertThat(repositorio.count()).isZero();
    }

    @Test
    void servicioDeProductosCaidoNoGuardaNada() {
        when(productos.obtener(1L)).thenThrow(new ServicioProductosNoDisponibleException("timeout", null));

        assertThatThrownBy(() -> servicio.crear(1L, 1, "mp-1"))
                .isInstanceOf(ServicioProductosNoDisponibleException.class);

        assertThat(repositorio.count()).isZero();
    }

    @Test
    void obtenerDevuelveElHistorialYListarTodosLosPedidos() {
        Pedido creado = servicio.crear(1L, 1, "mp-1");

        DetallePedido detalle = servicio.obtener(creado.getId());

        assertThat(detalle.pedido().getProductoId()).isEqualTo(1L);
        assertThat(detalle.historial()).extracting(t -> t.getEstado()).containsExactly(EstadoPedido.PENDIENTE);
        assertThat(servicio.listar()).hasSize(1);
    }

    @Test
    void laLecturaDesdeElPrimarioEsCriticaYLaOrdinariaNo(CapturedOutput salida) {
        Pedido creado = servicio.crear(1L, 1, "mp-1");

        int antes = salida.getOut().length();
        servicio.obtener(creado.getId());
        String ordinaria = salida.getOut().substring(antes);
        antes = salida.getOut().length();
        servicio.obtenerDesdePrimario(creado.getId());
        String critica = salida.getOut().substring(antes);

        // Sin réplicas en las pruebas, las dos van al primario; el log distingue la crítica.
        assertThat(ordinaria).contains("tx=read-only").doesNotContain("read=critical");
        assertThat(critica).contains("tx=read-only read=critical");
    }

    @Test
    void obtenerInexistenteLanzaNoEncontrado() {
        assertThatThrownBy(() -> servicio.obtener(-1L)).isInstanceOf(PedidoNoEncontradoException.class);
    }
}
