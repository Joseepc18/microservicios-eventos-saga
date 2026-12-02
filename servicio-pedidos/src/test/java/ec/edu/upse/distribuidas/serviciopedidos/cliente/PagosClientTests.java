package ec.edu.upse.distribuidas.serviciopedidos.cliente;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ec.edu.upse.distribuidas.pagos.v1.MotivoRechazo;
import ec.edu.upse.distribuidas.pagos.v1.ValidarMedioPagoRequest;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.MedioPagoNoValidoException;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.ServicioPagosNoDisponibleException;
import ec.edu.upse.distribuidas.serviciopedidos.mensajeria.TrazaMensaje;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.MDC;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** El cliente contra un servidor gRPC real en el mismo equipo. */
@ExtendWith(OutputCaptureExtension.class)
class PagosClientTests {

    private static final UUID CORRELACION = UUID.fromString("6f1a0d2e-8b0f-4a59-9a55-2f1f6f0c2a11");

    private final List<ManagedChannel> canales = new ArrayList<>();

    private ServidorPagosDePrueba servidor;

    @BeforeEach
    void levantarElServidor() throws IOException {
        servidor = new ServidorPagosDePrueba();
    }

    @AfterEach
    void cerrar() {
        canales.forEach(ManagedChannel::shutdownNow);
        servidor.close();
    }

    @Test
    void unMedioValidoNoLanzaNadaYEnviaLosDatosDelPedido(CapturedOutput salida) {
        PagosClient cliente = cliente(servidor.direccion(), Duration.ofSeconds(2));

        assertThatCode(() -> cliente.validar("mp-1", 149_980L, CORRELACION)).doesNotThrowAnyException();

        assertThat(servidor.recibidas).containsExactly(ValidarMedioPagoRequest.newBuilder()
                .setMedioPagoId("mp-1")
                .setMontoCentavos(149_980L)
                .setCorrelationId(CORRELACION.toString())
                .build());
        assertThat(servidor.deadlineRecibido).isBetween(1L, 2_000L);
        assertThat(salida.getOut()).contains("Medio de pago validado");
        assertThat(MDC.get(TrazaMensaje.MDC_KEY)).isNull();
    }

    @ParameterizedTest
    @CsvSource({
            "MOTIVO_RECHAZO_MEDIO_PAGO_INEXISTENTE, el medio de pago no existe",
            "MOTIVO_RECHAZO_MEDIO_PAGO_INACTIVO, el medio de pago está inactivo",
            "MOTIVO_RECHAZO_MONTO_SUPERA_LIMITE, el monto supera el límite por operación",
            "MOTIVO_RECHAZO_NO_ESPECIFICADO, servicio-pagos no indicó el motivo",
    })
    void unMedioNoValidoLanzaElMotivo(MotivoRechazo motivo, String texto) {
        servidor.rechazar(motivo);
        PagosClient cliente = cliente(servidor.direccion(), Duration.ofSeconds(2));

        assertThatThrownBy(() -> cliente.validar("mp-1", 100L, CORRELACION))
                .isInstanceOf(MedioPagoNoValidoException.class)
                .hasMessage("Medio de pago no válido: " + texto);
    }

    @Test
    void siNoContestaDentroDelDeadlineNoSeAsumeExito() {
        servidor.noContestar();
        PagosClient cliente = cliente(servidor.direccion(), Duration.ofMillis(500));

        assertThatThrownBy(() -> cliente.validar("mp-1", 100L, CORRELACION))
                .isInstanceOf(ServicioPagosNoDisponibleException.class)
                .hasMessage("El servicio de pagos no está disponible: sin respuesta en 500 ms (timeout)")
                .cause()
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED));
    }

    @Test
    void sinNadieEscuchandoEstaNoDisponible() {
        String direccion = servidor.direccion();
        servidor.close();
        PagosClient cliente = cliente(direccion, Duration.ofSeconds(2));

        assertThatThrownBy(() -> cliente.validar("mp-1", 100L, CORRELACION))
                .isInstanceOf(ServicioPagosNoDisponibleException.class)
                .hasMessage("El servicio de pagos no está disponible: sin conexión");
    }

    /** Lo que ocurre hoy en Compose: el nombre servicio-pagos no existe. */
    @Test
    void unNombreQueNoSeResuelveEstaNoDisponible() {
        PagosClient cliente = cliente("servicio-pagos.invalid:9090", Duration.ofSeconds(2));

        assertThatThrownBy(() -> cliente.validar("mp-1", 100L, CORRELACION))
                .isInstanceOf(ServicioPagosNoDisponibleException.class);
    }

    @ParameterizedTest
    @CsvSource({"INTERNAL", "UNIMPLEMENTED", "INVALID_ARGUMENT", "NOT_FOUND", "UNKNOWN"})
    void cualquierErrorGrpcSeTrataComoNoDisponible(Status.Code codigo) {
        servidor.fallar(codigo.toStatus());
        PagosClient cliente = cliente(servidor.direccion(), Duration.ofSeconds(2));

        assertThatThrownBy(() -> cliente.validar("mp-1", 100L, CORRELACION))
                .isInstanceOf(ServicioPagosNoDisponibleException.class)
                .hasMessage("El servicio de pagos no está disponible: respondió con el error gRPC " + codigo);
    }

    @Test
    void cuandoElServicioVuelveSeReconectaSinEsperarElRetrocesoDelCanal() throws Exception {
        int puerto = servidor.puerto();
        String direccion = servidor.direccion();
        servidor.close();
        PagosClient cliente = cliente(direccion, Duration.ofSeconds(2));
        // Varios fallos seguidos con pausas, para que el canal alargue su espera de reconexión.
        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> cliente.validar("mp-1", 100L, CORRELACION))
                    .isInstanceOf(ServicioPagosNoDisponibleException.class);
            Thread.sleep(1_000);
        }

        servidor = new ServidorPagosDePrueba(puerto);
        // La primera llamada tras volver puede fallar mientras se restablece la conexión.
        try {
            cliente.validar("mp-1", 100L, CORRELACION);
        } catch (ServicioPagosNoDisponibleException primera) {
            Thread.sleep(500);
        }

        assertThatCode(() -> cliente.validar("mp-1", 100L, CORRELACION)).doesNotThrowAnyException();
    }

    private PagosClient cliente(String direccion, Duration deadline) {
        ManagedChannel canal = ClientePagosConfig.crearCanal(direccion);
        canales.add(canal);
        return new PagosClient(canal, deadline);
    }
}
