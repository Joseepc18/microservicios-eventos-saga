package ec.edu.upse.distribuidas.serviciopedidos.excepcion;

import java.math.BigDecimal;

public class TotalFueraDeRangoException extends RuntimeException {

    public TotalFueraDeRangoException(BigDecimal maximo) {
        super("El total del pedido supera el máximo permitido (" + maximo.toPlainString() + "): reduzca la cantidad");
    }
}
