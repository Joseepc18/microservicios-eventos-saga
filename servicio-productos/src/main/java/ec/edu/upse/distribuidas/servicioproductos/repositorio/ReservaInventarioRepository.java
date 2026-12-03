package ec.edu.upse.distribuidas.servicioproductos.repositorio;

import ec.edu.upse.distribuidas.servicioproductos.dominio.EstadoReserva;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Acceso a {@code reserva_inventario}. Usa sentencias atómicas ({@code ON CONFLICT DO NOTHING} y
 * actualización condicional) para que dos instancias concurrentes nunca descuenten ni repongan el
 * stock de un pedido dos veces.
 */
@Repository
public class ReservaInventarioRepository {

    public record Reserva(long id, long pedidoId, long productoId, int cantidad, EstadoReserva estado) {
    }

    private final JdbcClient jdbc;

    public ReservaInventarioRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Reserva> buscarPorPedido(long pedidoId) {
        return jdbc.sql("""
                        SELECT id, pedido_id, producto_id, cantidad, estado
                        FROM reserva_inventario
                        WHERE pedido_id = :pedidoId""")
                .param("pedidoId", pedidoId)
                .query((rs, fila) -> new Reserva(
                        rs.getLong("id"),
                        rs.getLong("pedido_id"),
                        rs.getLong("producto_id"),
                        rs.getInt("cantidad"),
                        EstadoReserva.valueOf(rs.getString("estado"))))
                .optional();
    }

    /**
     * Registra la reserva del pedido si todavía no existe ninguna.
     *
     * @return {@code false} si el pedido ya tenía una reserva registrada
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean registrar(long pedidoId, long productoId, int cantidad) {
        return jdbc.sql("""
                        INSERT INTO reserva_inventario (pedido_id, producto_id, cantidad, estado, creada_en)
                        VALUES (:pedidoId, :productoId, :cantidad, :estado, :creadaEn)
                        ON CONFLICT DO NOTHING""")
                .param("pedidoId", pedidoId)
                .param("productoId", productoId)
                .param("cantidad", cantidad)
                .param("estado", EstadoReserva.RESERVADA.name())
                .param("creadaEn", ahora())
                .update() == 1;
    }

    /**
     * Pasa la reserva de {@code RESERVADA} a {@code LIBERADA} en una sola sentencia condicional.
     *
     * @return {@code true} solo la primera vez que se libera
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean marcarLiberada(long pedidoId) {
        return jdbc.sql("""
                        UPDATE reserva_inventario
                        SET estado = :liberada, liberada_en = :ahora
                        WHERE pedido_id = :pedidoId AND estado = :reservada""")
                .param("liberada", EstadoReserva.LIBERADA.name())
                .param("ahora", ahora())
                .param("pedidoId", pedidoId)
                .param("reservada", EstadoReserva.RESERVADA.name())
                .update() == 1;
    }

    private static OffsetDateTime ahora() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }
}
