package ec.edu.upse.distribuidas.serviciopedidos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** La migración V2 sobre una base que ya tenía pedidos de antes de la Saga. */
class MigracionSagaTests {

    @Test
    void conviertePedidosCreadosYCanceladosEnEstadosFinales() {
        var datos = new DriverManagerDataSource("jdbc:h2:mem:migracion;MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure().dataSource(datos).target("1").load().migrate();
        JdbcClient jdbc = JdbcClient.create(datos);
        jdbc.sql("""
                INSERT INTO pedido (producto_id, cantidad, total, estado, fecha) VALUES
                (1, 1, 10.00, 'CREADO', CURRENT_TIMESTAMP),
                (2, 1, 20.00, 'CANCELADO', CURRENT_TIMESTAMP)""").update();

        Flyway.configure().dataSource(datos).load().migrate();

        assertThat(jdbc.sql("SELECT producto_id, estado, motivo, correlation_id FROM pedido ORDER BY id")
                .query((rs, fila) -> tuple(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)))
                .list())
                .containsExactly(
                        tuple(1L, "CONFIRMADO", null, null),
                        tuple(2L, "RECHAZADO", "Cancelado antes de la Saga", null));
        assertThat(jdbc.sql("SELECT estado, motivo FROM pedido_transicion ORDER BY pedido_id")
                .query((rs, fila) -> tuple(rs.getString(1), rs.getString(2)))
                .list())
                .containsExactly(
                        tuple("CONFIRMADO", "Migrado desde el estado CREADO"),
                        tuple("RECHAZADO", "Migrado desde el estado CANCELADO"));
    }
}
