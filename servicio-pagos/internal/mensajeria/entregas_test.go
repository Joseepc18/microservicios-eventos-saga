package mensajeria

import (
	"bytes"
	"context"
	"errors"
	"io"
	"log/slog"
	"testing"
	"time"

	"github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/internal/eventos"
	"github.com/google/uuid"
	amqp "github.com/rabbitmq/amqp091-go"
)

type confirmador struct {
	ack, nack int
	reencolar bool
	err       error
}

func (a *confirmador) Ack(_ uint64, multiple bool) error {
	a.ack++
	if multiple {
		panic("ACK múltiple")
	}
	return a.err
}
func (a *confirmador) Nack(_ uint64, multiple, reencolar bool) error {
	a.nack++
	a.reencolar = reencolar
	if multiple {
		panic("NACK múltiple")
	}
	return a.err
}
func (a *confirmador) Reject(_ uint64, _ bool) error { panic("Reject inesperado") }

type publicadorPrueba func(context.Context, string, string, []byte, string, map[string]any) error

func (p publicadorPrueba) Publicar(ctx context.Context, ex, clave string, cuerpo []byte, id string, headers map[string]any) error {
	return p(ctx, ex, clave, cuerpo, id, headers)
}

func entregaPrueba(t *testing.T) (amqp.Delivery, *confirmador) {
	t.Helper()
	sobre, cuerpo, err := eventos.Nuevo(eventos.ProcesarPago, uuid.NewString(), map[string]any{"pedidoId": 1, "medioPagoId": "mp", "montoCentavos": 1250})
	if err != nil {
		t.Fatal(err)
	}
	ack := &confirmador{}
	return amqp.Delivery{Body: cuerpo, MessageId: sobre.EventID, DeliveryTag: 1, Acknowledger: ack}, ack
}

func loggerPrueba() *slog.Logger { return slog.New(slog.NewTextHandler(io.Discard, nil)) }

func TestAckSoloDespuesDeProcesar(t *testing.T) {
	d, ack := entregaPrueba(t)
	pub := publicadorPrueba(func(context.Context, string, string, []byte, string, map[string]any) error {
		t.Error("no se debe publicar un reintento")
		return nil
	})
	if err := atender(context.Background(), d, func(context.Context, eventos.Comando) error {
		if ack.ack != 0 {
			t.Error("ACK anterior al commit")
		}
		return nil
	}, pub, loggerPrueba(), time.Millisecond); err != nil {
		t.Fatal(err)
	}
	if ack.ack != 1 || ack.nack != 0 {
		t.Fatalf("%+v", ack)
	}
}

func TestReintentoConfirmadoConservaCuerpoYContador(t *testing.T) {
	d, ack := entregaPrueba(t)
	d.Headers = amqp.Table{"x-intentos": int32(1)}
	pub := publicadorPrueba(func(_ context.Context, ex, clave string, cuerpo []byte, id string, headers map[string]any) error {
		if ack.ack != 0 {
			t.Error("ACK anterior a confirmar publicación")
		}
		if ex != "" || clave != ColaPagos+".retry" || !bytes.Equal(cuerpo, d.Body) || id != d.MessageId || headers["x-intentos"] != int32(2) {
			t.Errorf("copia de reintento incorrecta")
		}
		return nil
	})
	if err := atender(context.Background(), d, func(context.Context, eventos.Comando) error { return errors.New("transitorio") }, pub, loggerPrueba(), time.Millisecond); err != nil {
		t.Fatal(err)
	}
	if ack.ack != 1 || ack.nack != 0 {
		t.Fatalf("%+v", ack)
	}
}

func TestReintentosAgotadosYFallosPermanentesVanALaDLQ(t *testing.T) {
	for _, permanente := range []bool{false, true} {
		d, ack := entregaPrueba(t)
		if !permanente {
			d.Headers = amqp.Table{"x-intentos": int32(3)}
		}
		pub := publicadorPrueba(func(context.Context, string, string, []byte, string, map[string]any) error {
			t.Error("no debe reintentar")
			return nil
		})
		err := atender(context.Background(), d, func(context.Context, eventos.Comando) error {
			if permanente {
				return eventos.ErrNoProcesable
			}
			return errors.New("transitorio")
		}, pub, loggerPrueba(), time.Millisecond)
		if err != nil || ack.nack != 1 || ack.reencolar || ack.ack != 0 {
			t.Fatalf("%+v %v", ack, err)
		}
	}
}

func TestMalformadoNoEjecutaElCobro(t *testing.T) {
	for _, cabeceraInvalida := range []bool{false, true} {
		d, ack := entregaPrueba(t)
		if cabeceraInvalida {
			d.Headers = amqp.Table{"x-intentos": "1"}
		} else {
			d.Body = []byte(`{"malformado":true}`)
		}
		err := atender(context.Background(), d, func(context.Context, eventos.Comando) error { t.Error("no debe ejecutar el cobro"); return nil }, nil, loggerPrueba(), time.Millisecond)
		if err != nil || ack.nack != 1 || ack.reencolar {
			t.Fatalf("%+v %v", ack, err)
		}
	}
}

func TestSinConfirmacionDelReintentoPausaYReencola(t *testing.T) {
	d, ack := entregaPrueba(t)
	inicio := time.Now()
	err := atender(context.Background(), d, func(context.Context, eventos.Comando) error { return errors.New("transitorio") },
		publicadorPrueba(func(context.Context, string, string, []byte, string, map[string]any) error { return ErrPublicacion }), loggerPrueba(), 10*time.Millisecond)
	if !errors.Is(err, ErrPublicacion) || ack.nack != 1 || !ack.reencolar || ack.ack != 0 || time.Since(inicio) < 10*time.Millisecond {
		t.Fatalf("%+v %v", ack, err)
	}
}

func TestCancelacionNoConfirmaUnaEntregaPendiente(t *testing.T) {
	d, ack := entregaPrueba(t)
	ctx, cancelar := context.WithCancel(context.Background())
	err := atender(ctx, d, func(context.Context, eventos.Comando) error { cancelar(); return ctx.Err() }, nil, loggerPrueba(), time.Millisecond)
	if !errors.Is(err, context.Canceled) || ack.ack != 0 || ack.nack != 0 {
		t.Fatalf("%+v %v", ack, err)
	}
}

func TestFalloDeAckSePropagaSinRepetirElCobro(t *testing.T) {
	d, ack := entregaPrueba(t)
	ack.err = errors.New("canal cerrado tras commit")
	llamadas := 0
	err := atender(context.Background(), d, func(context.Context, eventos.Comando) error { llamadas++; return nil }, nil, loggerPrueba(), time.Millisecond)
	if !errors.Is(err, ack.err) || llamadas != 1 || ack.nack != 0 {
		t.Fatalf("%+v %v", ack, err)
	}
}
