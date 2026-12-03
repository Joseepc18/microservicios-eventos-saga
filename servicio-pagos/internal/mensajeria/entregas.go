package mensajeria

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"time"

	"github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/internal/eventos"
	amqp "github.com/rabbitmq/amqp091-go"
)

type Procesar func(context.Context, eventos.Comando) error

func esperar(ctx context.Context, pausa time.Duration) bool {
	timer := time.NewTimer(pausa)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}

func intentosPrevios(headers amqp.Table) (int64, bool) {
	valor, existe := headers["x-intentos"]
	if !existe {
		return 0, true
	}
	var numero int64
	switch v := valor.(type) {
	case int8:
		numero = int64(v)
	case int16:
		numero = int64(v)
	case int32:
		numero = int64(v)
	case int64:
		numero = v
	case int:
		numero = int64(v)
	case uint8:
		numero = int64(v)
	default:
		return 0, false
	}
	return numero, numero >= 0
}

func atender(ctx context.Context, entrega amqp.Delivery, procesar Procesar, publicador eventos.Publicador, log *slog.Logger, pausa time.Duration) error {
	comando, err := eventos.Decodificar(entrega.Body)
	if err != nil {
		log.Error("Mensaje no procesable, va a DLQ", "error", err)
		return entrega.Nack(false, false)
	}
	logger := log.With("eventId", comando.EventID, "correlationId", comando.CorrelationID, "pedidoId", comando.PedidoID)
	previos, valido := intentosPrevios(entrega.Headers)
	if !valido {
		return entrega.Nack(false, false)
	}
	err = procesar(ctx, comando)
	if err == nil {
		logger.Info("Comando de cobro confirmado")
		return entrega.Ack(false)
	}
	if ctx.Err() != nil {
		return ctx.Err()
	} // Cerrar la conexión reencola la entrega sin confirmar.
	if errors.Is(err, eventos.ErrNoProcesable) || previos >= MaximoReintentos {
		logger.Error("Comando descartado a DLQ", "intentos", previos, "error", err)
		return entrega.Nack(false, false)
	}
	logger.Warn("Fallo transitorio de cobro", "reintento", previos+1, "error", err)
	if err := publicador.Publicar(ctx, "", ColaPagos+".retry", entrega.Body, comando.EventID,
		map[string]any{"x-intentos": int32(previos + 1)}); err != nil {
		logger.Warn("Reintento no publicado; pausa antes de reencolar", "error", err)
		if !esperar(ctx, pausa) {
			return ctx.Err()
		}
		if nack := entrega.Nack(false, true); nack != nil {
			return nack
		}
		return fmt.Errorf("%w: no se confirmó el reintento", ErrPublicacion)
	}
	return entrega.Ack(false)
}
