package ec.edu.upse.distribuidas.serviciopedidos.mensajeria;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.rabbitmq.client.Channel;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** ACK, duplicados, reintentos y DLQ, con el registro real sobre H2 y el canal simulado. */
@SpringBootTest
class AtencionEntregasTests {

    private static final String COLA = "pedidos.eventos";

    @Autowired
    private AtencionEntregas entregas;
    @Autowired
    private CodificadorSobre codificador;
    @Autowired
    private Outbox outbox;
    @Autowired
    private JdbcClient jdbc;

    @MockitoBean
    private PublicadorConfirmado publicador;

    private final Channel canal = mock(Channel.class);
    private final AtomicInteger efectos = new AtomicInteger();
    private final Consumer<Sobre> contar = sobre -> efectos.incrementAndGet();

    @BeforeEach
    void limpiar() {
        jdbc.sql("DELETE FROM mensaje_procesado").update();
        jdbc.sql("DELETE FROM outbox").update();
    }

    @Test
    void aplicaElEfectoRegistraElMensajeYHaceAck() throws IOException {
        entregas.atender(entrega(cuerpo(), null), canal, COLA, contar);

        assertThat(efectos).hasValue(1);
        assertThat(registrados()).isEqualTo(1);
        verify(canal).basicAck(7L, false);
    }

    @Test
    void unEventoRepetidoRecibeAckSinRepetirElEfecto() throws IOException {
        String cuerpo = cuerpo();

        entregas.atender(entrega(cuerpo, null), canal, COLA, contar);
        entregas.atender(entrega(cuerpo, null), canal, COLA, contar);

        assertThat(efectos).hasValue(1);
        verify(canal, times(2)).basicAck(7L, false);
    }

    @Test
    void unMensajeMalFormadoVaALaDlqSinReintentos() throws IOException {
        entregas.atender(entrega("no es json", null), canal, COLA, contar);

        assertThat(efectos).hasValue(0);
        verify(canal).basicNack(7L, false, false);
        verify(publicador, never()).publicar(anyString(), anyString(), any());
    }

    @Test
    void unFalloPermanenteVaALaDlqYNoQuedaRegistrado() throws IOException {
        entregas.atender(entrega(cuerpo(), null), canal, COLA, sobre -> {
            throw new MensajeNoProcesableException("tipo desconocido");
        });

        verify(canal).basicNack(7L, false, false);
        verify(publicador, never()).publicar(anyString(), anyString(), any());
        assertThat(registrados()).isZero();
    }

    @Test
    void unFalloTransitorioDeshaceTodoYPublicaUnaCopiaEnLaColaDeReintento() throws IOException {
        String cuerpo = cuerpo();

        entregas.atender(entrega(cuerpo, null), canal, COLA, sobre -> {
            outbox.guardar(codificador.nuevo("pago.comando.procesar", sobre.correlationId(), Map.of()));
            throw new IllegalStateException("base caída");
        });

        Message copia = copiaPublicada();
        assertThat(new String(copia.getBody(), StandardCharsets.UTF_8)).isEqualTo(cuerpo);
        assertThat(copia.getMessageProperties().<Integer>getHeader("x-intentos")).isEqualTo(1);
        assertThat(copia.getMessageProperties().getDeliveryMode()).isEqualTo(MessageDeliveryMode.PERSISTENT);
        verify(canal).basicAck(7L, false);
        // Ni el registro ni el outbox sobreviven a la transacción fallida: el reintento empieza de cero.
        assertThat(registrados()).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM outbox").query(Long.class).single()).isZero();
    }

    @Test
    void elTercerReintentoTodaviaSePublica() throws IOException {
        entregas.atender(entrega(cuerpo(), 2), canal, COLA, fallar());

        assertThat(copiaPublicada().getMessageProperties().<Integer>getHeader("x-intentos")).isEqualTo(3);
    }

    @Test
    void conLosTresReintentosAgotadosVaALaDlq() throws IOException {
        entregas.atender(entrega(cuerpo(), 3), canal, COLA, fallar());

        verify(canal).basicNack(7L, false, false);
        verify(publicador, never()).publicar(anyString(), anyString(), any());
    }

    @Test
    void siNoSePuedePublicarElReintentoElMensajeVuelveALaCola() throws IOException {
        doThrow(new AmqpConnectException(new IllegalStateException("sin broker")))
                .when(publicador).publicar(anyString(), anyString(), any());

        long inicio = System.nanoTime();
        entregas.atender(entrega(cuerpo(), null), canal, COLA, fallar());

        // Antes de reencolar hay una pausa (200 ms en las pruebas): sin ella giraría sin freno.
        assertThat(Duration.ofNanos(System.nanoTime() - inicio)).isGreaterThanOrEqualTo(Duration.ofMillis(200));
        verify(canal).basicNack(7L, false, true);
        verify(canal, never()).basicAck(7L, false);
    }

    private static Consumer<Sobre> fallar() {
        return sobre -> {
            throw new IllegalStateException("falla");
        };
    }

    private String cuerpo() {
        return codificador.codificar(
                codificador.nuevo("inventario.evento.reservado", UUID.randomUUID(), Map.of("pedidoId", 1)));
    }

    private static Message entrega(String cuerpo, Integer intentos) {
        MessageProperties propiedades = new MessageProperties();
        propiedades.setDeliveryTag(7L);
        if (intentos != null) {
            propiedades.setHeader("x-intentos", intentos);
        }
        return new Message(cuerpo.getBytes(StandardCharsets.UTF_8), propiedades);
    }

    private Message copiaPublicada() {
        ArgumentCaptor<Message> copia = ArgumentCaptor.forClass(Message.class);
        verify(publicador).publicar(eq(""), eq("pedidos.eventos.retry"), copia.capture());
        return copia.getValue();
    }

    private long registrados() {
        return jdbc.sql("SELECT COUNT(*) FROM mensaje_procesado").query(Long.class).single();
    }
}
