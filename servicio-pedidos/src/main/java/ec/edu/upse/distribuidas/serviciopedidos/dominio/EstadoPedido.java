package ec.edu.upse.distribuidas.serviciopedidos.dominio;

/** Estados de la Saga de un pedido (docs/diseno-eventos.md, sección 3). */
public enum EstadoPedido {
    /** Creado; esperando la reserva de inventario. */
    PENDIENTE,
    /** Reservado; esperando el cobro. */
    INVENTARIO_RESERVADO,
    /** Cobro rechazado; esperando que se libere la reserva. */
    COMPENSANDO,
    /** Éxito. Final. */
    CONFIRMADO,
    /** Fallo, sin efectos pendientes. Final. */
    RECHAZADO
}
