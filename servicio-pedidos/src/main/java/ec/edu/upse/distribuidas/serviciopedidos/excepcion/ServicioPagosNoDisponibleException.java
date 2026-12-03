package ec.edu.upse.distribuidas.serviciopedidos.excepcion;

/**
 * servicio-pagos no pudo validar el medio de pago: sin conexión, superó el deadline o devolvió un
 * error gRPC (responde 503).
 */
public class ServicioPagosNoDisponibleException extends RuntimeException {

    public ServicioPagosNoDisponibleException(String detalle, Throwable causa) {
        super("El servicio de pagos no está disponible: " + detalle, causa);
    }
}
