package ec.edu.upse.distribuidas.serviciopedidos.dominio;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "pedido")
public class Pedido {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Valor simple: no hay clave foránea hacia la base de servicio-productos. */
    @Column(name = "producto_id", nullable = false)
    private Long productoId;

    @Column(nullable = false)
    private Integer cantidad;

    @Column(nullable = false, precision = 14, scale = 2)
    private BigDecimal total;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private EstadoPedido estado;

    @Column(nullable = false)
    private Instant fecha;

    /** Viaja a servicio-pagos en el comando de cobro. Vacío en los pedidos anteriores a la Saga. */
    @Column(name = "medio_pago_id", length = 64)
    private String medioPagoId;

    /** Por qué se rechazó; vacío mientras no haya un rechazo. */
    @Column(length = 255)
    private String motivo;

    /** Acompaña a todos los mensajes del pedido y aparece en los logs de los tres servicios. */
    @Column(name = "correlation_id")
    private UUID correlationId;

    protected Pedido() {
    }

    public Pedido(Long productoId, Integer cantidad, BigDecimal total, String medioPagoId) {
        this.productoId = productoId;
        this.cantidad = cantidad;
        this.total = total;
        this.medioPagoId = medioPagoId;
        this.estado = EstadoPedido.PENDIENTE;
        this.fecha = Instant.now();
        this.correlationId = UUID.randomUUID();
    }

    public Long getId() {
        return id;
    }

    public Long getProductoId() {
        return productoId;
    }

    public Integer getCantidad() {
        return cantidad;
    }

    public BigDecimal getTotal() {
        return total;
    }

    public EstadoPedido getEstado() {
        return estado;
    }

    public Instant getFecha() {
        return fecha;
    }

    public String getMedioPagoId() {
        return medioPagoId;
    }

    public String getMotivo() {
        return motivo;
    }

    public UUID getCorrelationId() {
        return correlationId;
    }
}
