package pagos

import (
	"context"
	"errors"
	"log/slog"
	"strings"
	"time"
	"unicode/utf8"

	pb "github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/gen/pagosv1"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

var ErrNoExiste = errors.New("medio de pago inexistente")

// El saldo y los fallos transitorios pertenecen al cobro (#7), no a la validación.
type MedioPago struct {
	ID                 string
	Activo             bool
	LimiteCentavos     int64
	SaldoCentavos      int64
	FallosTransitorios int16
}

type Repositorio interface {
	Buscar(context.Context, string) (MedioPago, error)
}

type Servicio struct {
	pb.UnimplementedValidacionPagosServer
	repositorio Repositorio
	log         *slog.Logger
}

func NuevoServicio(repositorio Repositorio, log *slog.Logger) *Servicio {
	return &Servicio{repositorio: repositorio, log: log}
}

func (s *Servicio) ValidarMedioPago(ctx context.Context, req *pb.ValidarMedioPagoRequest) (*pb.ValidarMedioPagoResponse, error) {
	if req == nil || strings.TrimSpace(req.GetMedioPagoId()) == "" || utf8.RuneCountInString(req.GetMedioPagoId()) > 64 {
		return nil, status.Error(codes.InvalidArgument, "medio_pago_id es obligatorio y admite hasta 64 caracteres")
	}
	if req.GetMontoCentavos() < 0 {
		return nil, status.Error(codes.InvalidArgument, "monto_centavos no puede ser negativo")
	}
	// Menor que el deadline de 2 s del cliente Java; se propaga hasta PostgreSQL.
	ctx, cancelar := context.WithTimeout(ctx, time.Second)
	defer cancelar()
	medio, err := s.repositorio.Buscar(ctx, req.GetMedioPagoId())
	if err != nil && !errors.Is(err, ErrNoExiste) {
		s.log.ErrorContext(ctx, "No se pudo validar el medio de pago", "correlationId", req.GetCorrelationId(), "error", err)
		switch {
		case errors.Is(err, context.Canceled):
			return nil, status.Error(codes.Canceled, "validación cancelada")
		case errors.Is(err, context.DeadlineExceeded):
			return nil, status.Error(codes.DeadlineExceeded, "tiempo de validación agotado")
		default:
			return nil, status.Error(codes.Unavailable, "no se pudo consultar el medio de pago")
		}
	}
	respuesta := &pb.ValidarMedioPagoResponse{}
	switch {
	case errors.Is(err, ErrNoExiste):
		respuesta.Motivo = pb.MotivoRechazo_MOTIVO_RECHAZO_MEDIO_PAGO_INEXISTENTE
	case !medio.Activo:
		respuesta.Motivo = pb.MotivoRechazo_MOTIVO_RECHAZO_MEDIO_PAGO_INACTIVO
	case req.GetMontoCentavos() > medio.LimiteCentavos:
		respuesta.Motivo = pb.MotivoRechazo_MOTIVO_RECHAZO_MONTO_SUPERA_LIMITE
	default:
		respuesta.Valido = true
	}
	s.log.InfoContext(ctx, "Medio de pago validado", "correlationId", req.GetCorrelationId(),
		"medioPagoId", req.GetMedioPagoId(), "montoCentavos", req.GetMontoCentavos(),
		"valido", respuesta.Valido, "motivo", respuesta.Motivo.String())
	return respuesta, nil
}
