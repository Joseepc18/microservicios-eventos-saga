package ec.edu.upse.distribuidas.servicioproductos.mensajeria;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Tabla {@code outbox} (Transactional Outbox, docs/diseno-eventos.md, sección 5).
 *
 * <p>Todos los métodos exigen una transacción ya abierta ({@code MANDATORY}): un evento solo tiene
 * sentido si se guarda junto con el cambio de inventario que lo origina, y las filas que toma el
 * despachador deben seguir bloqueadas hasta que se marquen como enviadas.
 */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
public class Outbox {

    /** Mensaje todavía sin confirmar por el broker. */
    public record Pendiente(long id, UUID eventId, String tipo, UUID correlationId, String cuerpo) {
    }

    private final JdbcClient jdbc;
    private final CodificadorSobre codificador;

    public Outbox(JdbcClient jdbc, CodificadorSobre codificador) {
        this.jdbc = jdbc;
        this.codificador = codificador;
    }

    public void guardar(Sobre sobre) {
        jdbc.sql("""
                        INSERT INTO outbox (event_id, tipo, correlation_id, cuerpo, creado_en)
                        VALUES (:eventId, :tipo, :correlationId, :cuerpo, :creadoEn)""")
                .param("eventId", sobre.eventId())
                .param("tipo", sobre.tipo())
                .param("correlationId", sobre.correlationId())
                .param("cuerpo", codificador.codificar(sobre))
                .param("creadoEn", ahora())
                .update();
    }

    /**
     * Toma los pendientes más antiguos y los bloquea hasta el fin de la transacción. Las filas que
     * la otra instancia de {@code servicio-productos} ya tiene bloqueadas se saltan
     * ({@code SKIP LOCKED}), así que ambos despachadores no publican el mismo mensaje a la vez.
     */
    public List<Pendiente> bloquearPendientes(int limite) {
        return jdbc.sql("""
                        SELECT id, event_id, tipo, correlation_id, cuerpo FROM outbox
                        WHERE enviado_en IS NULL
                        ORDER BY id
                        LIMIT :limite
                        FOR UPDATE SKIP LOCKED""")
                .param("limite", limite)
                .query((rs, fila) -> new Pendiente(
                        rs.getLong("id"),
                        rs.getObject("event_id", UUID.class),
                        rs.getString("tipo"),
                        rs.getObject("correlation_id", UUID.class),
                        rs.getString("cuerpo")))
                .list();
    }

    public void marcarEnviado(long id) {
        jdbc.sql("UPDATE outbox SET enviado_en = :ahora WHERE id = :id")
                .param("ahora", ahora())
                .param("id", id)
                .update();
    }

    private static OffsetDateTime ahora() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }
}
