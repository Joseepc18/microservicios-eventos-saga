package salud

import (
	"context"
	"errors"
	"testing"
	"time"

	"google.golang.org/grpc/codes"
	pb "google.golang.org/grpc/health/grpc_health_v1"
	"google.golang.org/grpc/status"
)

func TestSaludDependeDePostgreSQL(t *testing.T) {
	for _, nombre := range []string{"", ServicioPagos} {
		for _, disponible := range []bool{true, false} {
			s := &Servicio{Ping: func(ctx context.Context) error {
				if limite, ok := ctx.Deadline(); !ok || time.Until(limite) > time.Second {
					t.Error("el healthcheck debe acotar la consulta a PostgreSQL")
				}
				if !disponible {
					return errors.New("sin conexión")
				}
				return nil
			}}
			respuesta, err := s.Check(context.Background(), &pb.HealthCheckRequest{Service: nombre})
			if err != nil {
				t.Fatal(err)
			}
			esperado := pb.HealthCheckResponse_SERVING
			if !disponible {
				esperado = pb.HealthCheckResponse_NOT_SERVING
			}
			if respuesta.GetStatus() != esperado {
				t.Fatalf("salud = %v; esperado %v", respuesta, esperado)
			}
		}
	}
}

func TestServicioDesconocido(t *testing.T) {
	s := &Servicio{Ping: func(context.Context) error { t.Fatal("no debe consultar la base"); return nil }}
	_, err := s.Check(context.Background(), &pb.HealthCheckRequest{Service: "desconocido"})
	if status.Code(err) != codes.NotFound {
		t.Fatal(err)
	}
}
