package ec.edu.upse.distribuidas.serviciopedidos.saga;

/** Tipos que pedidos emite y consume; cada uno es también su routing key (diseño, sección 4). */
public final class TiposMensaje {

    // Comandos que emite pedidos.
    public static final String RESERVAR_INVENTARIO = "inventario.comando.reservar";
    public static final String LIBERAR_INVENTARIO = "inventario.comando.liberar";
    public static final String PROCESAR_PAGO = "pago.comando.procesar";

    // Eventos que consume pedidos.
    public static final String INVENTARIO_RESERVADO = "inventario.evento.reservado";
    public static final String INVENTARIO_RECHAZADO = "inventario.evento.rechazado";
    public static final String INVENTARIO_LIBERADO = "inventario.evento.liberado";
    public static final String PAGO_APROBADO = "pago.evento.aprobado";
    public static final String PAGO_RECHAZADO = "pago.evento.rechazado";

    private TiposMensaje() {
    }
}
