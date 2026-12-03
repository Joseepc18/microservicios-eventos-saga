package ec.edu.upse.distribuidas.servicioproductos.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.rabbitmq.client.Channel;
import ec.edu.upse.distribuidas.servicioproductos.dominio.EstadoReserva;
import ec.edu.upse.distribuidas.servicioproductos.dominio.Producto;
import ec.edu.upse.distribuidas.servicioproductos.mensajeria.CodificadorSobre;
import ec.edu.upse.distribuidas.servicioproductos.mensajeria.PublicadorConfirmado;
import ec.edu.upse.distribuidas.servicioproductos.mensajeria.Sobre;
import ec.edu.upse.distribuidas.servicioproductos.repositorio.ReservaInventarioRepository;
import ec.edu.upse.distribuidas.servicioproductos.servicio.ProductoService;
import ec.edu.upse.distribuidas.servicioproductos.web.ProductoRequest;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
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
 * Reserva y liberación de inventario por mensajería: consumidor, registro de procesados,
 * reservas, stock y outbox reales sobre H2.
 */
@SpringBootTest
class SagaInventarioTests {

    private static final AtomicLong ETIQUETAS = new AtomicLong();

    @Autowired
    private ProductoService productos;
    @Autowired
    private ComandosInventarioListener consumidor;
    @Autowired
    private ReservaInventarioRepository reservas;
    @MockitoSpyBean
    private CodificadorSobre codificador;
    @Autowired
    private JdbcClient jdbc;

    @MockitoBean
    private PublicadorConfirmado publicador;

    private Producto producto;
    private UUID correlationId;

    @BeforeEach
    void preparar() {
        jdbc.sql("DELETE FROM outbox").update();
        jdbc.sql("DELETE FROM mensaje_procesado").update();
        jdbc.sql("DELETE FROM reserva_inventario").update();
        producto = productos.crear(new ProductoRequest("Monitor prueba", "desc", new BigDecimal("100.00"), 10));
        correlationId = UUID.randomUUID();
    }

    @Test
    void reservarDescuentaStockRegistraReservaYPublicaEventoEnOutbox() throws IOException {
        Channel canal = entregar(comandoReservar(101L, producto.getId(), 4));

        verificarAck(canal);
        assertThat(stockActual()).isEqualTo(6);
        var reserva = reservas.buscarPorPedido(101L).orElseThrow();
        assertThat(reserva.productoId()).isEqualTo(producto.getId());
        assertThat(reserva.cantidad()).isEqualTo(4);
        assertThat(reserva.estado()).isEqualTo(EstadoReserva.RESERVADA);

        Sobre evento = unicoMensaje("inventario.evento.reservado");
        assertThat(evento.correlationId()).isEqualTo(correlationId);
        assertThat(evento.entero("pedidoId")).isEqualTo(101L);
    }

    @Test
    void reservarTodoElStockDisponibleEsValido() throws IOException {
        verificarAck(entregar(comandoReservar(102L, producto.getId(), 10)));

        assertThat(stockActual()).isZero();
        assertThat(unicoMensaje("inventario.evento.reservado").entero("pedidoId")).isEqualTo(102L);
    }

    @Test
    void sinStockSuficientePublicaRechazoYNoCambiaElStock() throws IOException {
        Channel canal = entregar(comandoReservar(103L, producto.getId(), 15));

        verificarAck(canal);
        assertThat(stockActual()).isEqualTo(10);
        assertThat(reservas.buscarPorPedido(103L)).isEmpty();

        Sobre evento = unicoMensaje("inventario.evento.rechazado");
        assertThat(evento.correlationId()).isEqualTo(correlationId);
        assertThat(evento.entero("pedidoId")).isEqualTo(103L);
        assertThat(evento.texto("motivo", null)).contains("Stock insuficiente");
    }

    @Test
    void productoInexistentePublicaRechazoYNoDejaReserva() throws IOException {
        Channel canal = entregar(comandoReservar(104L, 999_999L, 1));

        verificarAck(canal);
        assertThat(reservas.buscarPorPedido(104L)).isEmpty();
        Sobre evento = unicoMensaje("inventario.evento.rechazado");
        assertThat(evento.texto("motivo", null)).contains("No existe el producto");
    }

    @Test
    void unComandoDeReservaRepetidoNoDescuentaDosVeces() throws IOException {
        String mismoMensaje = comandoReservar(105L, producto.getId(), 3);

        verificarAck(entregar(mismoMensaje));
        verificarAck(entregar(mismoMensaje));

        assertThat(stockActual()).isEqualTo(7);
        assertThat(tiposEnElOutbox()).containsExactly("inventario.evento.reservado");
    }

    @Test
    void dosComandosDeReservaConDistintoEventIdParaElMismoPedidoNoDescuentanDosVeces() throws IOException {
        verificarAck(entregar(comandoReservar(106L, producto.getId(), 3)));
        verificarAck(entregar(comandoReservar(106L, producto.getId(), 3)));

        assertThat(stockActual()).isEqualTo(7);
        assertThat(tiposEnElOutbox()).containsExactly("inventario.evento.reservado");
    }

    @Test
    void liberarReponeElStockUnaSolaVezYPublicaEventoLiberado() throws IOException {
        verificarAck(entregar(comandoReservar(107L, producto.getId(), 4)));
        assertThat(stockActual()).isEqualTo(6);

        String liberar = comandoLiberar(107L);
        verificarAck(entregar(liberar));
        // Mismo eventId repetido: descartado por mensaje_procesado.
        verificarAck(entregar(liberar));
        // Otro eventId para el mismo pedido: descartado por la transición condicional RESERVADA -> LIBERADA.
        verificarAck(entregar(comandoLiberar(107L)));

        assertThat(stockActual()).isEqualTo(10);
        assertThat(reservas.buscarPorPedido(107L).orElseThrow().estado()).isEqualTo(EstadoReserva.LIBERADA);
        assertThat(tiposEnElOutbox())
                .containsExactly("inventario.evento.reservado", "inventario.evento.liberado");

        Sobre evento = unicoMensaje("inventario.evento.liberado");
        assertThat(evento.correlationId()).isEqualTo(correlationId);
        assertThat(evento.entero("pedidoId")).isEqualTo(107L);
    }

    @Test
    void liberarSinReservaTipoDesconocidoODatosInvalidosVanALaDlq() throws IOException {
        Channel sinReserva = entregar(comandoLiberar(999L));
        Channel tipo = entregar(codificador.codificar(codificador.nuevo(
                "inventario.comando.otro", correlationId, Map.of("pedidoId", 1L))));
        Channel cantidadCero = entregar(codificador.codificar(codificador.nuevo(
                "inventario.comando.reservar", correlationId,
                Map.of("pedidoId", 108L, "productoId", producto.getId(), "cantidad", 0))));

        verify(sinReserva).basicNack(ETIQUETAS.get() - 2, false, false);
        verify(tipo).basicNack(ETIQUETAS.get() - 1, false, false);
        verify(cantidadCero).basicNack(ETIQUETAS.get(), false, false);
        assertThat(stockActual()).isEqualTo(10);
        assertThat(tiposEnElOutbox()).isEmpty();
    }

    @Test
    void siFallaGuardarElEventoNoQuedanNiElDescuentoNiLaReservaNiElRegistro() throws IOException {
        doThrow(new IllegalStateException("fallo al codificar respuesta"))
                .when(codificador).nuevo(eq("inventario.evento.reservado"), any(), any());

        entregar(comandoReservar(109L, producto.getId(), 4));

        assertThat(stockActual()).isEqualTo(10);
        assertThat(reservas.buscarPorPedido(109L)).isEmpty();
        assertThat(tiposEnElOutbox()).isEmpty();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM mensaje_procesado").query(Long.class).single()).isZero();
        verify(publicador).publicar(eq(""), eq("inventario.comandos.retry"), any());
    }

    private String comandoReservar(long pedidoId, long productoId, int cantidad) {
        return codificador.codificar(codificador.nuevo(
                "inventario.comando.reservar", correlationId,
                Map.of("pedidoId", pedidoId, "productoId", productoId, "cantidad", cantidad)));
    }

    private String comandoLiberar(long pedidoId) {
        return codificador.codificar(codificador.nuevo(
                "inventario.comando.liberar", correlationId, Map.of("pedidoId", pedidoId)));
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

    private int stockActual() {
        return productos.obtener(producto.getId()).getStock();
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
