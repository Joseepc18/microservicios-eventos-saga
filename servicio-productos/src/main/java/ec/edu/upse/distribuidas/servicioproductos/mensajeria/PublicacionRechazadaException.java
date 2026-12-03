package ec.edu.upse.distribuidas.servicioproductos.mensajeria;

/** El broker respondió, pero no aceptó el mensaje: lo rechazó o no tenía ninguna cola de destino. */
public class PublicacionRechazadaException extends RuntimeException {

    public PublicacionRechazadaException(String mensaje) {
        super(mensaje);
    }
}
