package ec.edu.upse.distribuidas.servicioproductos.mensajeria;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CodificadorSobreTests {

    private final ObjectMapper json = new ObjectMapper();
    private final CodificadorSobre codificador = new CodificadorSobre(json);

    @Test
    void codificaConElFormatoDelDiseno() throws Exception {
        UUID correlacion = UUID.randomUUID();
        Sobre sobre = codificador.nuevo("inventario.evento.rechazado", correlacion,
                Map.of("pedidoId", 7L, "motivo", "sin stock"));

        var cuerpo = json.readTree(codificador.codificar(sobre));

        assertThat(cuerpo.fieldNames()).toIterable()
                .containsExactly("eventId", "tipo", "fecha", "correlationId", "datos");
        assertThat(cuerpo.get("tipo").asText()).isEqualTo("inventario.evento.rechazado");
        assertThat(cuerpo.get("correlationId").asText()).isEqualTo(correlacion.toString());
        assertThat(Instant.parse(cuerpo.get("fecha").asText())).isEqualTo(sobre.fecha());
        assertThat(cuerpo.get("datos").get("pedidoId").isIntegralNumber()).isTrue();
        assertThat(cuerpo.get("datos").get("motivo").asText()).isEqualTo("sin stock");
    }

    @Test
    void decodificaLoQueCodifica() {
        Sobre original = codificador.nuevo("inventario.comando.reservar", UUID.randomUUID(),
                Map.of("pedidoId", 3, "productoId", 1, "cantidad", 2));

        Sobre leido = leer(codificador.codificar(original));

        assertThat(leido.eventId()).isEqualTo(original.eventId());
        assertThat(leido.tipo()).isEqualTo(original.tipo());
        assertThat(leido.fecha()).isEqualTo(original.fecha());
        assertThat(leido.correlationId()).isEqualTo(original.correlationId());
        assertThat(leido.enteroPositivo("pedidoId")).isEqualTo(3);
        assertThat(leido.enteroPositivo("productoId")).isEqualTo(1);
        assertThat(leido.cantidadPositiva("cantidad")).isEqualTo(2);
    }

    @Test
    void aceptaUnaFechaConDesplazamientoHorario() {
        Sobre sobre = leer("""
                {"eventId":"11111111-1111-1111-1111-111111111111","tipo":"x",
                 "fecha":"2026-12-02T10:00:00-05:00",
                 "correlationId":"22222222-2222-2222-2222-222222222222","datos":{}}""");

        assertThat(sobre.fecha()).isEqualTo(Instant.parse("2026-12-02T15:00:00Z"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "esto no es json",
            "[1,2]",
            "{}",
            "{\"eventId\":\"no-uuid\",\"tipo\":\"x\",\"fecha\":\"2026-12-02T15:00:00Z\","
                    + "\"correlationId\":\"22222222-2222-2222-2222-222222222222\",\"datos\":{}}",
            "{\"eventId\":\"11111111-1111-1111-1111-111111111111\",\"tipo\":\"x\",\"fecha\":\"ayer\","
                    + "\"correlationId\":\"22222222-2222-2222-2222-222222222222\",\"datos\":{}}",
            "{\"eventId\":\"11111111-1111-1111-1111-111111111111\",\"tipo\":\"x\","
                    + "\"fecha\":\"2026-12-02T15:00:00Z\","
                    + "\"correlationId\":\"22222222-2222-2222-2222-222222222222\"}"
    })
    void unMensajeMalFormadoEsNoProcesable(String cuerpo) {
        assertThatThrownBy(() -> leer(cuerpo)).isInstanceOf(MensajeNoProcesableException.class);
    }

    @Test
    void datosConTipoOValorInvalidoSonNoProcesables() {
        Sobre texto = codificador.nuevo("x", UUID.randomUUID(), Map.of("pedidoId", "7"));
        Sobre cero = codificador.nuevo("x", UUID.randomUUID(), Map.of("cantidad", 0));
        Sobre desborde = codificador.nuevo("x", UUID.randomUUID(), Map.of("cantidad", 3_000_000_000L));

        assertThatThrownBy(() -> texto.entero("pedidoId")).isInstanceOf(MensajeNoProcesableException.class);
        assertThatThrownBy(() -> cero.cantidadPositiva("cantidad")).isInstanceOf(MensajeNoProcesableException.class);
        assertThatThrownBy(() -> desborde.cantidadPositiva("cantidad"))
                .isInstanceOf(MensajeNoProcesableException.class);
    }

    private Sobre leer(String cuerpo) {
        return codificador.decodificar(cuerpo.getBytes(StandardCharsets.UTF_8));
    }
}
