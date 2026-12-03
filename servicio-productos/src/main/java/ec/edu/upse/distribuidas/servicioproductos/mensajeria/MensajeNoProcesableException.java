package ec.edu.upse.distribuidas.servicioproductos.mensajeria;

/**
 * Fallo permanente: el mensaje está mal formado o no corresponde a nada conocido. No se reintenta;
 * va directo a la DLQ.
 */
public class MensajeNoProcesableException extends RuntimeException {

    public MensajeNoProcesableException(String mensaje) {
        super(mensaje);
    }

    public MensajeNoProcesableException(String mensaje, Throwable causa) {
        super(mensaje, causa);
    }
}
