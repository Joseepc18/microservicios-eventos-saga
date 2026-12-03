package ec.edu.upse.distribuidas.serviciopedidos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ec.edu.upse.distribuidas.pagos.v1.MotivoRechazo;
import ec.edu.upse.distribuidas.serviciopedidos.cliente.ProductoDto;
import ec.edu.upse.distribuidas.serviciopedidos.cliente.ProductosClient;
import ec.edu.upse.distribuidas.serviciopedidos.cliente.ServidorPagosDePrueba;
import io.grpc.Status;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * {@code POST /pedidos} de punta a punta dentro de la aplicación: la configuración real del cliente
 * gRPC contra un servidor de prueba, y la base H2 para comprobar qué quedó guardado.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class ValidacionMedioPagoTests {

    private static final ServidorPagosDePrueba PAGOS = levantar();

    @DynamicPropertySource
    static void direccionDePagos(DynamicPropertyRegistry propiedades) {
        propiedades.add("pagos.client.direccion", PAGOS::direccion);
    }

    @AfterAll
    static void detener() {
        PAGOS.close();
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcClient jdbc;

    @MockitoBean
    private ProductosClient productos;

    @BeforeEach
    void limpiar() {
        jdbc.sql("DELETE FROM outbox").update();
        jdbc.sql("DELETE FROM pedido_transicion").update();
        jdbc.sql("DELETE FROM pedido").update();
        when(productos.obtener(1L)).thenReturn(new ProductoDto(1L, "Mouse", new BigDecimal("12.50")));
        PAGOS.recibidas.clear();
        PAGOS.aprobar();
    }

    @Test
    void conElMedioValidadoResponde202YGuardaElPedidoConSuComando(CapturedOutput salida) throws Exception {
        crear().andExpect(status().isAccepted());

        assertThat(filas("pedido")).isEqualTo(1);
        assertThat(filas("outbox")).isEqualTo(1);
        assertThat(PAGOS.recibidas).hasSize(1);
        assertThat(PAGOS.recibidas.get(0).getMontoCentavos()).isEqualTo(5_000L);
        String correlationId = PAGOS.recibidas.get(0).getCorrelationId();
        assertThat(correlationId)
                .isEqualTo(jdbc.sql("SELECT correlation_id FROM pedido").query(String.class).single());
        assertThat(salida.getOut().lines()).anyMatch(linea -> linea.contains("[correlationId=" + correlationId + "]")
                && linea.contains("Medio de pago validado por servicio-pagos: montoCentavos=5000"));
        // El deadline configurado en application.yml (2 s) llega al servidor.
        assertThat(PAGOS.deadlineRecibido).isBetween(1_000L, 2_000L);
    }

    @Test
    void conElMedioRechazadoResponde422SinGuardarNada(CapturedOutput salida) throws Exception {
        PAGOS.rechazar(MotivoRechazo.MOTIVO_RECHAZO_MONTO_SUPERA_LIMITE);

        crear().andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message")
                        .value("Medio de pago no válido: el monto supera el límite por operación"));

        String correlationId = PAGOS.recibidas.get(0).getCorrelationId();
        assertThat(salida.getOut().lines()).anyMatch(linea -> linea.contains("[correlationId=" + correlationId + "]")
                && linea.contains("Medio de pago rechazado por servicio-pagos: MOTIVO_RECHAZO_MONTO_SUPERA_LIMITE"));
        verificarQueNoSeGuardoNada();
    }

    @Test
    void conUnErrorGrpcResponde503SinGuardarNada(CapturedOutput salida) throws Exception {
        PAGOS.fallar(Status.INTERNAL);

        crear().andExpect(status().isServiceUnavailable());

        String correlationId = PAGOS.recibidas.get(0).getCorrelationId();
        assertThat(salida.getOut().lines()).anyMatch(linea -> linea.contains("[correlationId=" + correlationId + "]")
                && linea.contains("servicio-pagos no disponible:"));
        verificarQueNoSeGuardoNada();
    }

    @Test
    void siPagosNoContestaEnDosSegundosResponde503SinGuardarNada() throws Exception {
        PAGOS.noContestar();
        long inicio = System.nanoTime();

        crear().andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message")
                        .value("El servicio de pagos no está disponible: sin respuesta en 2000 ms (timeout)"));

        assertThat((System.nanoTime() - inicio) / 1_000_000).isBetween(1_900L, 10_000L);
        verificarQueNoSeGuardoNada();
    }

    private ResultActions crear() throws Exception {
        return mvc.perform(post("/pedidos").contentType(MediaType.APPLICATION_JSON)
                .content("{\"productoId\":1,\"cantidad\":4,\"medioPagoId\":\"mp-1\"}"));
    }

    private void verificarQueNoSeGuardoNada() {
        assertThat(filas("pedido")).isZero();
        assertThat(filas("pedido_transicion")).isZero();
        assertThat(filas("outbox")).isZero();
    }

    private long filas(String tabla) {
        return jdbc.sql("SELECT COUNT(*) FROM " + tabla).query(Long.class).single();
    }

    private static ServidorPagosDePrueba levantar() {
        try {
            return new ServidorPagosDePrueba();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
