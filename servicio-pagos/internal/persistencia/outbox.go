package persistencia

import (
	"context"
	"errors"
	"time"

	"github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/internal/eventos"
	"github.com/jackc/pgx/v5"
)

// Despachar publica hasta veinte filas, con una transacción breve por mensaje.
func (r Cobros) Despachar(ctx context.Context, publicador eventos.Publicador) error {
	for range 20 {
		hay, err := r.despacharUno(ctx, publicador)
		if err != nil || !hay {
			return err
		}
	}
	return nil
}

func (r Cobros) despacharUno(ctx context.Context, publicador eventos.Publicador) (bool, error) {
	ctx, cancelar := context.WithTimeout(ctx, 7*time.Second)
	defer cancelar()
	tx, err := r.Pool.Begin(ctx)
	if err != nil {
		return false, err
	}
	defer cerrarTransaccion(tx)
	var id int64
	var eventID, tipo, cuerpo string
	err = tx.QueryRow(ctx, `SELECT id, event_id::text, tipo, cuerpo FROM outbox
		WHERE enviado_en IS NULL ORDER BY id FOR UPDATE SKIP LOCKED LIMIT 1`).Scan(&id, &eventID, &tipo, &cuerpo)
	if errors.Is(err, pgx.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if err = publicador.Publicar(ctx, "saga.exchange", tipo, []byte(cuerpo), eventID, nil); err != nil {
		return false, err
	}
	if _, err = tx.Exec(ctx, `UPDATE outbox SET enviado_en = now() WHERE id = $1`, id); err != nil {
		return false, err
	}
	return true, tx.Commit(ctx)
}
