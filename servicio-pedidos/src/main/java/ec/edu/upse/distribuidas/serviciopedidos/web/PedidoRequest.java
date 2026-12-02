package ec.edu.upse.distribuidas.serviciopedidos.web;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record PedidoRequest(
        @NotNull @Positive Long productoId,
        @NotNull @Min(1) Integer cantidad,
        @NotBlank @Size(max = 64) String medioPagoId) {
}
