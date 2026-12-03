// Package eventos define el contrato JSON compartido con los participantes Java de la Saga.
package eventos

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/google/uuid"
)

const (
	ProcesarPago  = "pago.comando.procesar"
	PagoAprobado  = "pago.evento.aprobado"
	PagoRechazado = "pago.evento.rechazado"
)

var ErrNoProcesable = errors.New("mensaje no procesable")
var ErrTransitorioSimulado = errors.New("fallo transitorio de cobro simulado")

type Sobre struct {
	EventID       string          `json:"eventId"`
	Tipo          string          `json:"tipo"`
	Fecha         time.Time       `json:"fecha"`
	CorrelationID string          `json:"correlationId"`
	Datos         json.RawMessage `json:"datos"`
}

type Comando struct {
	Sobre
	PedidoID      int64
	MedioPagoID   string
	MontoCentavos int64
}

// Publicador solo retorna nil después de confirmar aceptación y enrutamiento del mensaje.
type Publicador interface {
	Publicar(context.Context, string, string, []byte, string, map[string]any) error
}

func Decodificar(cuerpo []byte) (Comando, error) {
	var sobre Sobre
	if err := json.Unmarshal(cuerpo, &sobre); err != nil {
		return Comando{}, fmt.Errorf("%w: JSON o fecha inválidos", ErrNoProcesable)
	}
	for _, campo := range []*string{&sobre.EventID, &sobre.CorrelationID} {
		id, err := uuid.Parse(*campo)
		if err != nil || len(*campo) != 36 {
			return Comando{}, fmt.Errorf("%w: eventId y correlationId deben ser UUID", ErrNoProcesable)
		}
		*campo = id.String()
	}
	if sobre.Tipo != ProcesarPago || sobre.Fecha.IsZero() {
		return Comando{}, fmt.Errorf("%w: tipo desconocido o fecha ausente", ErrNoProcesable)
	}
	var datos map[string]json.RawMessage
	if err := json.Unmarshal(sobre.Datos, &datos); err != nil || datos == nil {
		return Comando{}, fmt.Errorf("%w: datos debe ser un objeto", ErrNoProcesable)
	}
	var pedido, monto *int64
	var medio *string
	if err := json.Unmarshal(datos["pedidoId"], &pedido); err != nil || pedido == nil || *pedido <= 0 {
		return Comando{}, fmt.Errorf("%w: pedidoId debe ser un entero positivo de 64 bits", ErrNoProcesable)
	}
	if err := json.Unmarshal(datos["montoCentavos"], &monto); err != nil || monto == nil || *monto < 0 {
		return Comando{}, fmt.Errorf("%w: montoCentavos debe ser un entero no negativo de 64 bits", ErrNoProcesable)
	}
	if err := json.Unmarshal(datos["medioPagoId"], &medio); err != nil || medio == nil ||
		strings.TrimSpace(*medio) == "" || utf8.RuneCountInString(*medio) > 64 {
		return Comando{}, fmt.Errorf("%w: medioPagoId debe ser texto de 1 a 64 caracteres", ErrNoProcesable)
	}
	return Comando{Sobre: sobre, PedidoID: *pedido, MedioPagoID: *medio, MontoCentavos: *monto}, nil
}

func Nuevo(tipo, correlacion string, datos any) (Sobre, []byte, error) {
	cuerpoDatos, err := json.Marshal(datos)
	if err != nil {
		return Sobre{}, nil, err
	}
	sobre := Sobre{EventID: uuid.NewString(), Tipo: tipo, Fecha: time.Now().UTC().Truncate(time.Millisecond),
		CorrelationID: correlacion, Datos: cuerpoDatos}
	cuerpo, err := json.Marshal(sobre)
	return sobre, cuerpo, err
}
