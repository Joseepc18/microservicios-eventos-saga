package ec.edu.upse.distribuidas.serviciopedidos.cliente;

import ec.edu.upse.distribuidas.pagos.v1.MotivoRechazo;
import ec.edu.upse.distribuidas.pagos.v1.ValidacionPagosGrpc;
import ec.edu.upse.distribuidas.pagos.v1.ValidarMedioPagoRequest;
import ec.edu.upse.distribuidas.pagos.v1.ValidarMedioPagoResponse;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.MedioPagoNoValidoException;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.ServicioPagosNoDisponibleException;
import ec.edu.upse.distribuidas.serviciopedidos.mensajeria.TrazaMensaje;
import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cliente gRPC de servicio-pagos (contrato {@code proto/pagos/v1/pagos.proto}). Solo una respuesta
 * con {@code valido=true} deja continuar: cualquier otra cosa termina en una excepción.
 */
public class PagosClient {

    private static final Logger log = LoggerFactory.getLogger(PagosClient.class);

    private final ManagedChannel canal;
    private final Duration deadline;

    public PagosClient(ManagedChannel canal, Duration deadline) {
        this.canal = canal;
        this.deadline = deadline;
    }

    /**
     * Comprueba que el medio de pago pueda usarse para el monto. No cobra ni reserva fondos.
     *
     * @throws MedioPagoNoValidoException         si servicio-pagos lo rechaza
     * @throws ServicioPagosNoDisponibleException ante cualquier error gRPC, incluido el deadline
     */
    public void validar(String medioPagoId, long montoCentavos, UUID correlationId) {
        try (TrazaMensaje traza = TrazaMensaje.de(correlationId)) {
            ValidarMedioPagoResponse respuesta = consultar(ValidarMedioPagoRequest.newBuilder()
                    .setMedioPagoId(medioPagoId)
                    .setMontoCentavos(montoCentavos)
                    .setCorrelationId(correlationId.toString())
                    .build());
            if (!respuesta.getValido()) {
                log.info("Medio de pago rechazado por servicio-pagos: {}", respuesta.getMotivo());
                throw new MedioPagoNoValidoException(describir(respuesta.getMotivo()));
            }
            log.info("Medio de pago validado por servicio-pagos: montoCentavos={}", montoCentavos);
        }
    }

    private ValidarMedioPagoResponse consultar(ValidarMedioPagoRequest solicitud) {
        // Tras varios fallos el canal espera cada vez más antes de reconectar (hasta 2 minutos):
        // sin esto, servicio-pagos seguiría pareciendo caído un rato después de volver.
        if (canal.getState(false) == ConnectivityState.TRANSIENT_FAILURE) {
            canal.resetConnectBackoff();
        }
        try {
            // El deadline se fija en cada llamada: es un instante, no una duración.
            return ValidacionPagosGrpc.newBlockingStub(canal)
                    .withDeadlineAfter(deadline.toMillis(), TimeUnit.MILLISECONDS)
                    .validarMedioPago(solicitud);
        } catch (StatusRuntimeException e) {
            log.warn("servicio-pagos no disponible: {}", e.getStatus(), e);
            throw new ServicioPagosNoDisponibleException(detalle(e), e);
        }
    }

    private String detalle(StatusRuntimeException error) {
        return switch (error.getStatus().getCode()) {
            case DEADLINE_EXCEEDED -> "sin respuesta en " + deadline.toMillis() + " ms (timeout)";
            case UNAVAILABLE -> "sin conexión";
            default -> "respondió con el error gRPC " + error.getStatus().getCode();
        };
    }

    private static String describir(MotivoRechazo motivo) {
        return switch (motivo) {
            case MOTIVO_RECHAZO_MEDIO_PAGO_INEXISTENTE -> "el medio de pago no existe";
            case MOTIVO_RECHAZO_MEDIO_PAGO_INACTIVO -> "el medio de pago está inactivo";
            case MOTIVO_RECHAZO_MONTO_SUPERA_LIMITE -> "el monto supera el límite por operación";
            // Sin especificar, o un valor que este cliente todavía no conoce: sigue siendo un rechazo.
            default -> "servicio-pagos no indicó el motivo";
        };
    }
}
