package ec.edu.upse.distribuidas.serviciopedidos.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.rabbitmq.client.Channel;
import ec.edu.upse.distribuidas.serviciopedidos.cliente.PagosClient;
import ec.edu.upse.distribuidas.serviciopedidos.cliente.ProductoDto;
import ec.edu.upse.distribuidas.serviciopedidos.cliente.ProductosClient;
import ec.edu.upse.distribuidas.serviciopedidos.dominio.EstadoPedido;
import ec.edu.upse.distribuidas.serviciopedidos.dominio.Pedido;
import ec.edu.upse.distribuidas.serviciopedidos.mensajeria.CodificadorSobre;
import ec.edu.upse.distribuidas.serviciopedidos.mensajeria.PublicadorConfirmado;
import ec.edu.upse.distribuidas.serviciopedidos.mensajeria.Sobre;
import ec.edu.upse.distribuidas.serviciopedidos.repositorio.PedidoRepository;
import ec.edu.upse.distribuidas.serviciopedidos.repositorio.TransicionPedidoRepository;
import ec.edu.upse.distribuidas.serviciopedidos.servicio.PedidoService;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * La Saga completa publicando a mano los eventos de respuesta, como harían productos y pagos:
 * consumidor, registro de procesados, estados, historial y outbox reales sobre H2.
 */
@SpringBootTest
class SagaPedidosTests {

    private static final AtomicLong ETIQUETAS = new AtomicLong();

    @Autowired
    private PedidoService servicio;
    @Autowired
    private EventosPedidoListener consumidor;
    @Autowired
    private PedidoRepository pedidos;
    @Autowired
    private TransicionPedidoRepository historial;
    @MockitoSpyBean
    private CodificadorSobre codificador;
    @Autowired
    private JdbcClient jdbc;

    @MockitoBean
    private ProductosClient productos;
    /** Simulado: sin comportamiento indicado, el medio de pago se da por validado. */
    @MockitoBean
    private PagosClient pagos;
    @MockitoBean
    private PublicadorConfirmado publicador;

    private Pedido pedido;

    @BeforeEach
    void crearUnPedido() {
        jdbc.sql("DELETE FROM outbox").update();
        jdbc.sql("DELETE FROM mensaje_procesado").update();
        historial.deleteAll();
        pedidos.deleteAll();
        when(productos.obtener(1L)).thenReturn(new ProductoDto(1L, "Mouse", new BigDecimal("12.50")));
        pedido = servicio.crear(1L, 4, "mp-1");
    }

    @Test
    void crearDejaElPedidoPendienteYElComandoDeReservaEnElOutbox() {
        assertThat(estado()).isEqualTo(EstadoPedido.PENDIENTE);
        assertThat(pedido.getTotal()).isEqualByComparingTo("50.00");
        assertThat(transiciones()).containsExactly(tuple(null, EstadoPedido.PENDIENTE, null));

        Sobre reservar = unicoMensaje("inventario.comando.reservar");
        assertThat(reservar.correlationId()).isEqualTo(pedido.getCorrelationId());
        assertThat(reservar.entero("pedidoId")).isEqualTo(pedido.getId());
        assertThat(reservar.entero("productoId")).isEqualTo(1);
        assertThat(reservar.entero("cantidad")).isEqualTo(4);
    }

    @Test
    void flujoExitoso() throws IOException {
        recibir("inventario.evento.reservado", Map.of());

        assertThat(estado()).isEqualTo(EstadoPedido.INVENTARIO_RESERVADO);
        Sobre cobro = unicoMensaje("pago.comando.procesar");
        assertThat(cobro.correlationId()).isEqualTo(pedido.getCorrelationId());
        assertThat(cobro.entero("pedidoId")).isEqualTo(pedido.getId());
        assertThat(cobro.entero("montoCentavos")).isEqualTo(5000);
        assertThat(cobro.texto("medioPagoId", null)).isEqualTo("mp-1");

        recibir("pago.evento.aprobado", Map.of("cobroId", "c-1"));

        assertThat(estado()).isEqualTo(EstadoPedido.CONFIRMADO);
        assertThat(transiciones()).containsExactly(
                tuple(null, EstadoPedido.PENDIENTE, null),
                tuple(EstadoPedido.PENDIENTE, EstadoPedido.INVENTARIO_RESERVADO, null),
                tuple(EstadoPedido.INVENTARIO_RESERVADO, EstadoPedido.CONFIRMADO, null));
    }

    @Test
    void unCobroRechazadoSeCompensaLiberandoElInventario() throws IOException {
        recibir("inventario.evento.reservado", Map.of());
        recibir("pago.evento.rechazado", Map.of("motivo", "saldo insuficiente"));

        assertThat(estado()).isEqualTo(EstadoPedido.COMPENSANDO);
        assertThat(unicoMensaje("inventario.comando.liberar").entero("pedidoId")).isEqualTo(pedido.getId());

        recibir("inventario.evento.liberado", Map.of());

        Pedido rechazado = pedidos.findById(pedido.getId()).orElseThrow();
        assertThat(rechazado.getEstado()).isEqualTo(EstadoPedido.RECHAZADO);
        assertThat(rechazado.getMotivo()).isEqualTo("saldo insuficiente");
        assertThat(transiciones()).containsExactly(
                tuple(null, EstadoPedido.PENDIENTE, null),
                tuple(EstadoPedido.PENDIENTE, EstadoPedido.INVENTARIO_RESERVADO, null),
                tuple(EstadoPedido.INVENTARIO_RESERVADO, EstadoPedido.COMPENSANDO, "saldo insuficiente"),
                tuple(EstadoPedido.COMPENSANDO, EstadoPedido.RECHAZADO, null));
    }

    @Test
    void sinStockElPedidoSeRechazaSinCompensacion() throws IOException {
        recibir("inventario.evento.rechazado", Map.of("motivo", "sin stock"));

        Pedido rechazado = pedidos.findById(pedido.getId()).orElseThrow();
        assertThat(rechazado.getEstado()).isEqualTo(EstadoPedido.RECHAZADO);
        assertThat(rechazado.getMotivo()).isEqualTo("sin stock");
        assertThat(tiposEnElOutbox()).containsExactly("inventario.comando.reservar");
    }

    @Test
    void unEventoRepetidoNoCambiaElEstadoDosVeces() throws IOException {
        String reservado = evento("inventario.evento.reservado", Map.of());

        Channel primero = entregar(reservado);
        Channel segundo = entregar(reservado);

        verificarAck(primero);
        verificarAck(segundo);
        assertThat(transiciones()).hasSize(2);
        assertThat(tiposEnElOutbox())
                .containsExactly("inventario.comando.reservar", "pago.comando.procesar");
    }

    @Test
    void unEventoQueNoCorrespondeAlEstadoSeIgnoraYSeConfirma() throws IOException {
        Channel canal = entregar(evento("pago.evento.aprobado", Map.of()));

        verificarAck(canal);
        assertThat(estado()).isEqualTo(EstadoPedido.PENDIENTE);
        assertThat(transiciones()).hasSize(1);
    }

    @Test
    void unEstadoFinalNoCambiaConOtroEvento() throws IOException {
        recibir("inventario.evento.rechazado", Map.of("motivo", "sin stock"));
        recibir("inventario.evento.reservado", Map.of());

        assertThat(estado()).isEqualTo(EstadoPedido.RECHAZADO);
        assertThat(tiposEnElOutbox()).containsExactly("inventario.comando.reservar");
    }

    @Test
    void unTipoDesconocidoOUnPedidoInexistenteVanALaDlq() throws IOException {
        Channel tipo = entregar(evento("inventario.evento.otro", Map.of()));
        Channel inexistente = entregar(codificador.codificar(codificador.nuevo(
                "inventario.evento.reservado", pedido.getCorrelationId(), Map.of("pedidoId", -1))));

        verify(tipo).basicNack(ETIQUETAS.get() - 1, false, false);
        verify(inexistente).basicNack(ETIQUETAS.get(), false, false);
        assertThat(estado()).isEqualTo(EstadoPedido.PENDIENTE);
    }

    @Test
    void siFallaElComandoSiguienteNoQuedaNiElEstadoNiElRegistroDelEvento() throws IOException {
        // Falla al preparar el cobro, ya con el estado y el historial cambiados en la transacción.
        doThrow(new IllegalStateException("sin comando"))
                .when(codificador).nuevo(eq("pago.comando.procesar"), any(), any());

        entregar(evento("inventario.evento.reservado", Map.of()));

        assertThat(estado()).isEqualTo(EstadoPedido.PENDIENTE);
        assertThat(transiciones()).hasSize(1);
        assertThat(tiposEnElOutbox()).containsExactly("inventario.comando.reservar");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM mensaje_procesado").query(Long.class).single()).isZero();
        // Es un fallo transitorio: sale una copia por la cola de reintento.
        verify(publicador).publicar(eq(""), eq("pedidos.eventos.retry"), any());
    }

    @Test
    void unMotivoMasLargoQueLaColumnaSeRecorta() throws IOException {
        recibir("inventario.evento.rechazado", Map.of("motivo", "x".repeat(300)));

        Pedido rechazado = pedidos.findById(pedido.getId()).orElseThrow();
        assertThat(rechazado.getEstado()).isEqualTo(EstadoPedido.RECHAZADO);
        assertThat(rechazado.getMotivo()).isEqualTo("x".repeat(255));
    }

    /** Un evento nuevo sobre el pedido de la prueba. */
    private void recibir(String tipo, Map<String, Object> extra) throws IOException {
        verificarAck(entregar(evento(tipo, extra)));
    }

    private String evento(String tipo, Map<String, Object> extra) {
        Map<String, Object> datos = new HashMap<>(extra);
        datos.put("pedidoId", pedido.getId());
        return codificador.codificar(codificador.nuevo(tipo, pedido.getCorrelationId(), datos));
    }

    private Channel entregar(String cuerpo) throws IOException {
        MessageProperties propiedades = new MessageProperties();
        propiedades.setDeliveryTag(ETIQUETAS.incrementAndGet());
        Channel canal = mock(Channel.class);
        consumidor.recibir(new Message(cuerpo.getBytes(StandardCharsets.UTF_8), propiedades), canal);
        return canal;
    }

    private static void verificarAck(Channel canal) throws IOException {
        verify(canal, times(1)).basicAck(anyLong(), eq(false));
    }

    private EstadoPedido estado() {
        return pedidos.findById(pedido.getId()).orElseThrow().getEstado();
    }

    private List<Tuple> transiciones() {
        return historial.findByPedidoIdOrderById(pedido.getId()).stream()
                .map(t -> tuple(t.getEstadoAnterior(), t.getEstado(), t.getMotivo()))
                .toList();
    }

    private List<String> tiposEnElOutbox() {
        return jdbc.sql("SELECT tipo FROM outbox ORDER BY id").query(String.class).list();
    }

    private Sobre unicoMensaje(String tipo) {
        List<String> cuerpos = jdbc.sql("SELECT cuerpo FROM outbox WHERE tipo = :tipo")
                .param("tipo", tipo).query(String.class).list();
        assertThat(cuerpos).hasSize(1);
        return codificador.decodificar(cuerpos.get(0).getBytes(StandardCharsets.UTF_8));
    }
}
