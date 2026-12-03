package persistencia

import (
	"context"
	"errors"

	"github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/internal/pagos"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

type Medios struct {
	Pool *pgxpool.Pool
}

func (r Medios) Buscar(ctx context.Context, id string) (pagos.MedioPago, error) {
	var medio pagos.MedioPago
	err := r.Pool.QueryRow(ctx, `SELECT id, activo, limite_centavos, saldo_centavos, fallos_transitorios
		FROM medio_pago WHERE id = $1`, id).Scan(&medio.ID, &medio.Activo, &medio.LimiteCentavos,
		&medio.SaldoCentavos, &medio.FallosTransitorios)
	if errors.Is(err, pgx.ErrNoRows) {
		return pagos.MedioPago{}, pagos.ErrNoExiste
	}
	return medio, err
}
