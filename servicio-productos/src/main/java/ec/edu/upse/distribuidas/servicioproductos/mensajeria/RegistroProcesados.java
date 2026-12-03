package ec.edu.upse.distribuidas.servicioproductos.mensajeria;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Tabla {@code mensaje_procesado}: hace idempotente el consumo (la entrega es "al menos una vez"). */
@Repository
public class RegistroProcesados {

    private final JdbcClient jdbc;

    public RegistroProcesados(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Anota el mensaje dentro de la transacción que aplica su efecto: si el efecto falla, la
     * anotación también se deshace y el mensaje se puede volver a procesar.
     *
     * @return {@code false} si ese {@code eventId} ya estaba registrado
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean registrar(Sobre sobre) {
        return jdbc.sql("""
                        INSERT INTO mensaje_procesado (event_id, tipo, fecha, correlation_id, procesado_en)
                        VALUES (:eventId, :tipo, :fecha, :correlationId, :procesadoEn)
                        ON CONFLICT DO NOTHING""")
                .param("eventId", sobre.eventId())
                .param("tipo", sobre.tipo())
                .param("fecha", OffsetDateTime.ofInstant(sobre.fecha(), ZoneOffset.UTC))
                .param("correlationId", sobre.correlationId())
                .param("procesadoEn", OffsetDateTime.now(ZoneOffset.UTC))
                .update() == 1;
    }
}
