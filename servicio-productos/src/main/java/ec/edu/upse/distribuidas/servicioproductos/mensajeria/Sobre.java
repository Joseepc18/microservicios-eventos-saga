package ec.edu.upse.distribuidas.servicioproductos.mensajeria;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.UUID;

/**
 * Formato común de los mensajes (docs/diseno-eventos.md, sección 4).
 *
 * @param eventId       identifica el mensaje; no cambia al reenviarlo y sirve para descartar duplicados
 * @param tipo          qué es el mensaje (igual a su routing key original); el consumidor decide según esto
 * @param fecha         cuándo se generó
 * @param correlationId uno por pedido; permite seguirlo en los logs de los tres servicios
 * @param datos         contenido propio de cada tipo
 */
public record Sobre(UUID eventId, String tipo, Instant fecha, UUID correlationId, JsonNode datos) {

    /** Campo entero obligatorio de {@code datos}. */
    public long entero(String campo) {
        JsonNode valor = datos.get(campo);
        if (valor == null || !valor.isIntegralNumber() || !valor.canConvertToLong()) {
            throw new MensajeNoProcesableException("datos." + campo + " debe ser un número entero");
        }
        return valor.longValue();
    }

    /** Campo entero positivo ({@code >= 1}) obligatorio de {@code datos}. */
    public long enteroPositivo(String campo) {
        long valor = entero(campo);
        if (valor <= 0) {
            throw new MensajeNoProcesableException("datos." + campo + " debe ser un entero positivo");
        }
        return valor;
    }

    /** Campo entero positivo de 32 bits ({@code 1..Integer.MAX_VALUE}) obligatorio de {@code datos}. */
    public int cantidadPositiva(String campo) {
        long valor = enteroPositivo(campo);
        if (valor > Integer.MAX_VALUE) {
            throw new MensajeNoProcesableException("datos." + campo + " supera el máximo entero permitido");
        }
        return (int) valor;
    }

    /** Campo de texto de {@code datos}; si falta o está vacío se usa {@code porDefecto}. */
    public String texto(String campo, String porDefecto) {
        JsonNode valor = datos.get(campo);
        return valor != null && valor.isTextual() && !valor.asText().isBlank() ? valor.asText() : porDefecto;
    }
}
