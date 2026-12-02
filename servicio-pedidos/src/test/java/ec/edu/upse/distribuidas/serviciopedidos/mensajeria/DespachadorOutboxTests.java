package ec.edu.upse.distribuidas.serviciopedidos.mensajeria;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Outbox real sobre H2; el broker se simula. */
@SpringBootTest
class DespachadorOutboxTests {

    @Autowired
    private Outbox outbox;
    @Autowired
    private DespachadorOutbox despachador;
    @Autowired
    private CodificadorSobre codificador;
    @Autowired
    private PlatformTransactionManager transacciones;
    @Autowired
    private JdbcClient jdbc;

    @MockitoBean
    private PublicadorConfirmado publicador;

    private TransactionTemplate transaccion;

    @BeforeEach
    void limpiar() {
        jdbc.sql("DELETE FROM outbox").update();
        transaccion = new TransactionTemplate(transacciones);
    }

    @Test
    void publicaConElTipoComoRoutingKeyYMarcaComoEnviado() {
        Sobre sobre = guardar("inventario.comando.reservar");

        despachador.despachar();
        despachador.despachar();

        ArgumentCaptor<Message> enviado = ArgumentCaptor.forClass(Message.class);
        // La segunda pasada no vuelve a publicarlo.
        verify(publicador, times(1)).publicar(eq("saga.exchange"), eq("inventario.comando.reservar"),
                enviado.capture());
        assertThat(new String(enviado.getValue().getBody(), StandardCharsets.UTF_8))
                .isEqualTo(codificador.codificar(sobre));
        assertThat(enviado.getValue().getMessageProperties().getDeliveryMode())
                .isEqualTo(MessageDeliveryMode.PERSISTENT);
        assertThat(pendientes()).isEmpty();
    }

    @Test
    void conElBrokerCaidoTodoQuedaPendienteYNoSeSigueIntentando() {
        guardar("inventario.comando.reservar");
        guardar("pago.comando.procesar");
        doThrow(new AmqpConnectException(new IllegalStateException("sin broker")))
                .when(publicador).publicar(anyString(), anyString(), any());

        despachador.despachar();

        verify(publicador, times(1)).publicar(anyString(), anyString(), any());
        assertThat(pendientes()).containsExactly("inventario.comando.reservar", "pago.comando.procesar");

        // Al volver el broker, salen.
        doNothing().when(publicador).publicar(anyString(), anyString(), any());
        despachador.despachar();

        assertThat(pendientes()).isEmpty();
    }

    @Test
    void unMensajeSinRutaNoSeMarcaComoEnviadoPeroNoDetieneALosDemas() {
        guardar("inventario.comando.reservar");
        guardar("pago.comando.procesar");
        doThrow(new PublicacionRechazadaException("sin ruta"))
                .when(publicador).publicar(anyString(), eq("inventario.comando.reservar"), any());

        despachador.despachar();

        assertThat(pendientes()).containsExactly("inventario.comando.reservar");
    }

    @Test
    void siLaTransaccionDelNegocioFallaElMensajeNoQuedaEnElOutbox() {
        assertThatThrownBy(() -> transaccion.executeWithoutResult(estado -> {
            outbox.guardar(codificador.nuevo("x", UUID.randomUUID(), Map.of()));
            throw new IllegalStateException("falla el negocio");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(pendientes()).isEmpty();
    }

    @Test
    void noSePuedeGuardarFueraDeUnaTransaccion() {
        Sobre sobre = codificador.nuevo("x", UUID.randomUUID(), Map.of());

        assertThatThrownBy(() -> outbox.guardar(sobre)).isInstanceOf(IllegalTransactionStateException.class);
    }

    private Sobre guardar(String tipo) {
        Sobre sobre = codificador.nuevo(tipo, UUID.randomUUID(), Map.of("pedidoId", 1));
        transaccion.executeWithoutResult(estado -> outbox.guardar(sobre));
        return sobre;
    }

    private List<String> pendientes() {
        return jdbc.sql("SELECT tipo FROM outbox WHERE enviado_en IS NULL ORDER BY id")
                .query(String.class).list();
    }
}
