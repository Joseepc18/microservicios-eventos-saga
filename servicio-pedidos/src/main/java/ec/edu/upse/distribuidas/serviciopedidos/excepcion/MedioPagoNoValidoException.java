package ec.edu.upse.distribuidas.serviciopedidos.excepcion;

/** servicio-pagos respondió que el medio de pago no sirve para este pedido (responde 422). */
public class MedioPagoNoValidoException extends RuntimeException {

    public MedioPagoNoValidoException(String motivo) {
        super("Medio de pago no válido: " + motivo);
    }
}
