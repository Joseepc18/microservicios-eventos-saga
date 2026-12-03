package persistencia

import (
	"context"
	"errors"
	"fmt"
	"time"

	"github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/internal/eventos"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

type Cobros struct{ Pool *pgxpool.Pool }

func cerrarTransaccion(tx pgx.Tx) {
	ctx, cancelar := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancelar()
	_ = tx.Rollback(ctx)
}

// Procesar confirma en una sola transacción el registro, el saldo, el cobro y el evento.
// Solo cuando retorna nil puede el consumidor confirmar la entrega a RabbitMQ.
func (r Cobros) Procesar(ctx context.Context, comando eventos.Comando) error {
	ctx, cancelar := context.WithTimeout(ctx, 5*time.Second)
	defer cancelar()
	tx, err := r.Pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer cerrarTransaccion(tx)
	// Las claves negativas no colisionan con el bloqueo positivo de las migraciones.
	// Serializa pedidos repetidos incluso si llegan con eventId distintos.
	if _, err = tx.Exec(ctx, `SELECT pg_advisory_xact_lock($1)`, -comando.PedidoID); err != nil {
		return err
	}
	registro, err := tx.Exec(ctx, `INSERT INTO mensaje_procesado (event_id, tipo, fecha, correlation_id)
		VALUES ($1, $2, $3, $4) ON CONFLICT (event_id) DO NOTHING`, comando.EventID, comando.Tipo, comando.Fecha, comando.CorrelationID)
	if err != nil {
		return err
	}
	if registro.RowsAffected() == 0 {
		return tx.Commit(ctx)
	}
	var existente bool
	if err = tx.QueryRow(ctx, `SELECT EXISTS (SELECT 1 FROM cobro WHERE pedido_id = $1)`, comando.PedidoID).Scan(&existente); err != nil {
		return err
	}
	if existente {
		return tx.Commit(ctx)
	}

	var activo bool
	var limite, saldo int64
	var fallos int16
	err = tx.QueryRow(ctx, `SELECT activo, limite_centavos, saldo_centavos, fallos_transitorios
		FROM medio_pago WHERE id = $1 FOR UPDATE`, comando.MedioPagoID).Scan(&activo, &limite, &saldo, &fallos)
	motivo := ""
	switch {
	case errors.Is(err, pgx.ErrNoRows):
		motivo = "Medio de pago inexistente"
	case err != nil:
		return err
	case !activo:
		motivo = "Medio de pago inactivo"
	case comando.MontoCentavos > limite:
		motivo = "Monto superior al límite por operación"
	}
	if motivo == "" && fallos > 0 {
		var intento int
		err = tx.QueryRow(ctx, `INSERT INTO intento_cobro (pedido_id, fallos) VALUES ($1, 1)
			ON CONFLICT (pedido_id) DO UPDATE SET fallos = intento_cobro.fallos + 1
			WHERE intento_cobro.fallos < $2 RETURNING fallos`, comando.PedidoID, fallos).Scan(&intento)
		if err != nil && !errors.Is(err, pgx.ErrNoRows) {
			return err
		}
		if err == nil {
			if _, err = tx.Exec(ctx, `DELETE FROM mensaje_procesado WHERE event_id = $1`, comando.EventID); err != nil {
				return err
			}
			if err = tx.Commit(ctx); err != nil {
				return err
			}
			return fmt.Errorf("%w: pedido=%d intento=%d/%d", eventos.ErrTransitorioSimulado, comando.PedidoID, intento, fallos)
		}
	}
	if motivo == "" && saldo < comando.MontoCentavos {
		motivo = "Saldo insuficiente"
	}
	estado, tipo := "RECHAZADO", eventos.PagoRechazado
	datos := map[string]any{"pedidoId": comando.PedidoID}
	if motivo == "" {
		actualizado, err := tx.Exec(ctx, `UPDATE medio_pago SET saldo_centavos = saldo_centavos - $1
			WHERE id = $2 AND saldo_centavos >= $1`, comando.MontoCentavos, comando.MedioPagoID)
		if err != nil {
			return err
		}
		if actualizado.RowsAffected() != 1 {
			return errors.New("el saldo cambió durante el cobro")
		}
		estado, tipo = "APROBADO", eventos.PagoAprobado
	} else {
		datos["motivo"] = motivo
	}
	var cobroID int64
	if err = tx.QueryRow(ctx, `INSERT INTO cobro (pedido_id, medio_pago_id, monto_centavos, estado, motivo, correlation_id)
		VALUES ($1, $2, $3, $4, NULLIF($5, ''), $6) RETURNING id`, comando.PedidoID, comando.MedioPagoID,
		comando.MontoCentavos, estado, motivo, comando.CorrelationID).Scan(&cobroID); err != nil {
		return err
	}
	if motivo == "" {
		datos["cobroId"] = cobroID
	}
	sobre, cuerpo, err := eventos.Nuevo(tipo, comando.CorrelationID, datos)
	if err != nil {
		return err
	}
	if _, err = tx.Exec(ctx, `INSERT INTO outbox (event_id, tipo, correlation_id, cuerpo) VALUES ($1, $2, $3, $4)`,
		sobre.EventID, sobre.Tipo, sobre.CorrelationID, string(cuerpo)); err != nil {
		return err
	}
	return tx.Commit(ctx)
}
