package ec.edu.upse.distribuidas.serviciopedidos.dominio;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** Una línea del historial de un pedido. Se escribe en la misma transacción que el cambio de estado. */
@Entity
@Table(name = "pedido_transicion")
public class TransicionPedido {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "pedido_id", nullable = false)
    private Long pedidoId;

    /** Vacío en la creación. */
    @Enumerated(EnumType.STRING)
    @Column(name = "estado_anterior", length = 20)
    private EstadoPedido estadoAnterior;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private EstadoPedido estado;

    @Column(length = 255)
    private String motivo;

    @Column(nullable = false)
    private Instant fecha;

    protected TransicionPedido() {
    }

    public TransicionPedido(Long pedidoId, EstadoPedido estadoAnterior, EstadoPedido estado, String motivo) {
        this.pedidoId = pedidoId;
        this.estadoAnterior = estadoAnterior;
        this.estado = estado;
        this.motivo = motivo;
        this.fecha = Instant.now();
    }

    public EstadoPedido getEstadoAnterior() {
        return estadoAnterior;
    }

    public EstadoPedido getEstado() {
        return estado;
    }

    public String getMotivo() {
        return motivo;
    }

    public Instant getFecha() {
        return fecha;
    }
}
