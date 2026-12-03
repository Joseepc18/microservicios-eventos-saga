package ec.edu.upse.distribuidas.servicioproductos.mensajeria;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Convierte el {@link Sobre} a JSON y viceversa. El cuerpo es JSON plano, sin cabeceras de tipos de
 * Java, para que lo lean por igual los servicios Java y el servicio Go.
 */
@Component
public class CodificadorSobre {

    private static final int LARGO_MAXIMO_TIPO = 80;

    private final ObjectMapper json;

    public CodificadorSobre(ObjectMapper json) {
        this.json = json;
    }

    /** Un mensaje nuevo, con su propio {@code eventId}. */
    public Sobre nuevo(String tipo, UUID correlationId, Map<String, ?> datos) {
        return new Sobre(UUID.randomUUID(), tipo, Instant.now().truncatedTo(ChronoUnit.MILLIS),
                correlationId, json.valueToTree(datos));
    }

    public String codificar(Sobre sobre) {
        ObjectNode nodo = json.createObjectNode();
        nodo.put("eventId", sobre.eventId().toString());
        nodo.put("tipo", sobre.tipo());
        nodo.put("fecha", sobre.fecha().toString());
        nodo.put("correlationId", sobre.correlationId().toString());
        nodo.set("datos", sobre.datos());
        try {
            return json.writeValueAsString(nodo);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("No se pudo serializar el mensaje " + sobre.eventId(), e);
        }
    }

    /**
     * Lee un mensaje recibido.
     *
     * @throws MensajeNoProcesableException si no cumple el formato; reintentarlo no lo arreglaría
     */
    public Sobre decodificar(byte[] cuerpo) {
        JsonNode raiz;
        try {
            raiz = json.readTree(cuerpo);
        } catch (IOException e) {
            throw new MensajeNoProcesableException("El cuerpo no es un JSON válido", e);
        }
        if (raiz == null || !raiz.isObject()) {
            throw new MensajeNoProcesableException("El cuerpo no es un objeto JSON");
        }
        String tipo = obligatorio(raiz, "tipo");
        if (tipo.length() > LARGO_MAXIMO_TIPO) {
            throw new MensajeNoProcesableException("tipo supera los " + LARGO_MAXIMO_TIPO + " caracteres");
        }
        JsonNode datos = raiz.get("datos");
        if (datos == null || !datos.isObject()) {
            throw new MensajeNoProcesableException("Falta el objeto datos");
        }
        return new Sobre(uuid(raiz, "eventId"), tipo, fecha(raiz), uuid(raiz, "correlationId"), datos);
    }

    private static String obligatorio(JsonNode raiz, String campo) {
        JsonNode valor = raiz.get(campo);
        if (valor == null || !valor.isTextual() || valor.asText().isBlank()) {
            throw new MensajeNoProcesableException("Falta el campo " + campo);
        }
        return valor.asText();
    }

    private static UUID uuid(JsonNode raiz, String campo) {
        try {
            return UUID.fromString(obligatorio(raiz, campo));
        } catch (IllegalArgumentException e) {
            throw new MensajeNoProcesableException(campo + " no es un UUID", e);
        }
    }

    private static Instant fecha(JsonNode raiz) {
        try {
            return OffsetDateTime.parse(obligatorio(raiz, "fecha")).toInstant();
        } catch (DateTimeParseException e) {
            throw new MensajeNoProcesableException("fecha no es una fecha ISO 8601", e);
        }
    }
}
