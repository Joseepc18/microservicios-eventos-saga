package ec.edu.upse.distribuidas.servicioproductos.saga;

/** Tipos que productos consume y emite; cada uno es también su routing key (diseño, sección 4). */
public final class TiposMensaje {

    // Comandos que consume productos.
    public static final String RESERVAR_INVENTARIO = "inventario.comando.reservar";
    public static final String LIBERAR_INVENTARIO = "inventario.comando.liberar";

    // Eventos que emite productos.
    public static final String INVENTARIO_RESERVADO = "inventario.evento.reservado";
    public static final String INVENTARIO_RECHAZADO = "inventario.evento.rechazado";
    public static final String INVENTARIO_LIBERADO = "inventario.evento.liberado";

    private TiposMensaje() {
    }
}
