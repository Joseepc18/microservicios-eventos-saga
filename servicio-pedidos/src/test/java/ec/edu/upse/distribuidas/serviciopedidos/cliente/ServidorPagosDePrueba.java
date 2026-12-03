package ec.edu.upse.distribuidas.serviciopedidos.cliente;

import ec.edu.upse.distribuidas.pagos.v1.MotivoRechazo;
import ec.edu.upse.distribuidas.pagos.v1.ValidacionPagosGrpc;
import ec.edu.upse.distribuidas.pagos.v1.ValidarMedioPagoRequest;
import ec.edu.upse.distribuidas.pagos.v1.ValidarMedioPagoResponse;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Grpc;
import io.grpc.InsecureServerCredentials;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * servicio-pagos de prueba: un servidor gRPC real, en un puerto libre del equipo, que responde lo
 * que cada prueba le indique y anota lo que recibe.
 */
public class ServidorPagosDePrueba implements AutoCloseable {

    /** Solicitudes recibidas, en orden. */
    public final List<ValidarMedioPagoRequest> recibidas = new CopyOnWriteArrayList<>();

    /** Milisegundos de deadline que traía la última solicitud; {@code null} si no traía ninguno. */
    public volatile Long deadlineRecibido;

    private volatile Consumer<StreamObserver<ValidarMedioPagoResponse>> comportamiento;

    private final Server servidor;

    public ServidorPagosDePrueba() throws IOException {
        this(0);
    }

    public ServidorPagosDePrueba(int puerto) throws IOException {
        aprobar();
        servidor = Grpc.newServerBuilderForPort(puerto, InsecureServerCredentials.create())
                .addService(new ValidacionPagosGrpc.ValidacionPagosImplBase() {
                    @Override
                    public void validarMedioPago(ValidarMedioPagoRequest solicitud,
                                                 StreamObserver<ValidarMedioPagoResponse> respuesta) {
                        recibidas.add(solicitud);
                        Deadline deadline = Context.current().getDeadline();
                        deadlineRecibido = deadline == null ? null : deadline.timeRemaining(TimeUnit.MILLISECONDS);
                        comportamiento.accept(respuesta);
                    }
                })
                .build()
                .start();
    }

    public String direccion() {
        return "localhost:" + servidor.getPort();
    }

    public int puerto() {
        return servidor.getPort();
    }

    public void aprobar() {
        responder(ValidarMedioPagoResponse.newBuilder().setValido(true).build());
    }

    public void rechazar(MotivoRechazo motivo) {
        responder(ValidarMedioPagoResponse.newBuilder().setValido(false).setMotivo(motivo).build());
    }

    public void fallar(Status estado) {
        comportamiento = respuesta -> respuesta.onError(estado.asRuntimeException());
    }

    /** Recibe la solicitud y nunca contesta: el cliente debe cortar por su deadline. */
    public void noContestar() {
        comportamiento = respuesta -> {
        };
    }

    private void responder(ValidarMedioPagoResponse mensaje) {
        comportamiento = respuesta -> {
            respuesta.onNext(mensaje);
            respuesta.onCompleted();
        };
    }

    @Override
    public void close() {
        servidor.shutdownNow();
        try {
            servidor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
