package salud

import (
	"context"
	"time"

	"google.golang.org/grpc/codes"
	pb "google.golang.org/grpc/health/grpc_health_v1"
	"google.golang.org/grpc/status"
)

const ServicioPagos = "pagos.v1.ValidacionPagos"

type Servicio struct {
	pb.UnimplementedHealthServer
	Ping func(context.Context) error
}

func (s *Servicio) Check(ctx context.Context, req *pb.HealthCheckRequest) (*pb.HealthCheckResponse, error) {
	if req.GetService() != "" && req.GetService() != ServicioPagos {
		return nil, status.Error(codes.NotFound, "servicio desconocido")
	}
	ctx, cancelar := context.WithTimeout(ctx, time.Second)
	defer cancelar()
	estado := pb.HealthCheckResponse_SERVING
	if err := s.Ping(ctx); err != nil {
		estado = pb.HealthCheckResponse_NOT_SERVING
	}
	return &pb.HealthCheckResponse{Status: estado}, nil
}
