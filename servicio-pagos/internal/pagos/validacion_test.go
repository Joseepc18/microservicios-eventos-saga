package pagos

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"math"
	"net"
	"strings"
	"testing"
	"time"

	pb "github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/gen/pagosv1"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/status"
	"google.golang.org/grpc/test/bufconn"
)

type repositorioFunc func(context.Context, string) (MedioPago, error)

func (f repositorioFunc) Buscar(ctx context.Context, id string) (MedioPago, error) {
	return f(ctx, id)
}

func cliente(t *testing.T, repo Repositorio) pb.ValidacionPagosClient {
	t.Helper()
	listener := bufconn.Listen(1024 * 1024)
	servidor := grpc.NewServer()
	pb.RegisterValidacionPagosServer(servidor, NuevoServicio(repo, slog.New(slog.NewTextHandler(io.Discard, nil))))
	go func() { _ = servidor.Serve(listener) }()
	t.Cleanup(func() { servidor.Stop(); _ = listener.Close() })
	conexion, err := grpc.NewClient("passthrough:///pruebas", grpc.WithTransportCredentials(insecure.NewCredentials()),
		grpc.WithContextDialer(func(ctx context.Context, _ string) (net.Conn, error) { return listener.DialContext(ctx) }))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conexion.Close() })
	return pb.NewValidacionPagosClient(conexion)
}

func TestValidacionPorGRPC(t *testing.T) {
	casos := []struct {
		nombre string
		medio  MedioPago
		err    error
		monto  int64
		valido bool
		motivo pb.MotivoRechazo
	}{
		{nombre: "válido", medio: MedioPago{Activo: true, LimiteCentavos: 1000}, monto: 500, valido: true},
		{nombre: "límite exacto", medio: MedioPago{Activo: true, LimiteCentavos: 1000}, monto: 1000, valido: true},
		{nombre: "cero es válido para productos gratuitos", medio: MedioPago{Activo: true}, valido: true},
		{nombre: "monto de 64 bits", medio: MedioPago{Activo: true, LimiteCentavos: math.MaxInt64}, monto: math.MaxInt64, valido: true},
		{nombre: "inexistente", err: ErrNoExiste, monto: 1, motivo: pb.MotivoRechazo_MOTIVO_RECHAZO_MEDIO_PAGO_INEXISTENTE},
		{nombre: "inactivo", medio: MedioPago{LimiteCentavos: 1000}, monto: 500, motivo: pb.MotivoRechazo_MOTIVO_RECHAZO_MEDIO_PAGO_INACTIVO},
		{nombre: "inactivo tiene prioridad sobre límite", monto: 500, motivo: pb.MotivoRechazo_MOTIVO_RECHAZO_MEDIO_PAGO_INACTIVO},
		{nombre: "supera límite", medio: MedioPago{Activo: true, LimiteCentavos: 1000}, monto: 1001, motivo: pb.MotivoRechazo_MOTIVO_RECHAZO_MONTO_SUPERA_LIMITE},
		{nombre: "sin saldo supera validación", medio: MedioPago{Activo: true, LimiteCentavos: 1000, SaldoCentavos: 0}, monto: 500, valido: true},
		{nombre: "fallo transitorio se reserva para el cobro", medio: MedioPago{Activo: true, LimiteCentavos: 1000, FallosTransitorios: 2}, monto: 500, valido: true},
	}
	for _, caso := range casos {
		t.Run(caso.nombre, func(t *testing.T) {
			c := cliente(t, repositorioFunc(func(ctx context.Context, id string) (MedioPago, error) {
				if id != "mp-prueba" {
					t.Errorf("id consultado: %s", id)
				}
				if limite, ok := ctx.Deadline(); !ok || time.Until(limite) > time.Second {
					t.Error("la consulta debe tener un timeout de 1 s")
				}
				return caso.medio, caso.err
			}))
			ctx, cancelar := context.WithTimeout(context.Background(), 3*time.Second)
			defer cancelar()
			respuesta, err := c.ValidarMedioPago(ctx, &pb.ValidarMedioPagoRequest{
				MedioPagoId: "mp-prueba", MontoCentavos: caso.monto, CorrelationId: "correlacion-prueba"})
			if err != nil {
				t.Fatal(err)
			}
			if respuesta.GetValido() != caso.valido || respuesta.GetMotivo() != caso.motivo {
				t.Fatalf("respuesta = %v; esperado válido=%v motivo=%v", respuesta, caso.valido, caso.motivo)
			}
		})
	}
}

func TestEntradaInvalidaNoConsultaLaBase(t *testing.T) {
	c := cliente(t, repositorioFunc(func(context.Context, string) (MedioPago, error) {
		t.Error("no debe consultar PostgreSQL para una solicitud inválida")
		return MedioPago{}, nil
	}))
	for _, req := range []*pb.ValidarMedioPagoRequest{
		{}, {MedioPagoId: "   "}, {MedioPagoId: strings.Repeat("a", 65)}, {MedioPagoId: "mp", MontoCentavos: -1},
	} {
		_, err := c.ValidarMedioPago(context.Background(), req)
		if status.Code(err) != codes.InvalidArgument {
			t.Errorf("solicitud %v: %v", req, err)
		}
	}
}

func TestFalloDeBaseNuncaDevuelveValido(t *testing.T) {
	c := cliente(t, repositorioFunc(func(context.Context, string) (MedioPago, error) {
		return MedioPago{Activo: true, LimiteCentavos: 1000}, errors.New("base no disponible")
	}))
	respuesta, err := c.ValidarMedioPago(context.Background(), &pb.ValidarMedioPagoRequest{MedioPagoId: "mp", MontoCentavos: 1})
	if status.Code(err) != codes.Unavailable || respuesta != nil {
		t.Fatalf("respuesta=%v error=%v", respuesta, err)
	}
}

func TestTimeoutDeBase(t *testing.T) {
	c := cliente(t, repositorioFunc(func(ctx context.Context, _ string) (MedioPago, error) {
		<-ctx.Done()
		return MedioPago{}, ctx.Err()
	}))
	inicio := time.Now()
	ctx, cancelar := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancelar()
	respuesta, err := c.ValidarMedioPago(ctx, &pb.ValidarMedioPagoRequest{MedioPagoId: "mp"})
	if status.Code(err) != codes.DeadlineExceeded || respuesta != nil {
		t.Fatalf("respuesta=%v error=%v", respuesta, err)
	}
	if time.Since(inicio) >= 2*time.Second {
		t.Fatal("el servidor debe responder antes del deadline de Java")
	}
}

func TestCancelacionSePropagaAlRepositorio(t *testing.T) {
	iniciado := make(chan struct{})
	cancelado := make(chan struct{})
	c := cliente(t, repositorioFunc(func(ctx context.Context, _ string) (MedioPago, error) {
		close(iniciado)
		<-ctx.Done()
		close(cancelado)
		return MedioPago{}, ctx.Err()
	}))
	ctx, cancelar := context.WithCancel(context.Background())
	defer cancelar()
	fin := make(chan error, 1)
	go func() {
		_, err := c.ValidarMedioPago(ctx, &pb.ValidarMedioPagoRequest{MedioPagoId: "mp"})
		fin <- err
	}()
	select {
	case <-iniciado:
	case <-time.After(2 * time.Second):
		t.Fatal("el repositorio no recibió la llamada")
	}
	cancelar()
	if err := <-fin; status.Code(err) != codes.Canceled {
		t.Fatalf("error = %v", err)
	}
	select {
	case <-cancelado:
	case <-time.After(time.Second):
		t.Fatal("no se propagó la cancelación")
	}
}
