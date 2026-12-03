package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log/slog"
	"net"
	"os"
	"os/signal"
	"strconv"
	"syscall"
	"time"

	pb "github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/gen/pagosv1"
	"github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/internal/mensajeria"
	"github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/internal/pagos"
	"github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/internal/persistencia"
	"github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/internal/salud"
	"github.com/jackc/pgx/v5/pgxpool"
	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials/insecure"
	healthpb "google.golang.org/grpc/health/grpc_health_v1"
	"google.golang.org/protobuf/encoding/protojson"
)

func main() {
	log := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	if err := ejecutar(log, os.Args[1:]); err != nil {
		log.Error("servicio-pagos", "error", err)
		os.Exit(1)
	}
}

func puerto() (string, error) {
	valor := os.Getenv("GRPC_PORT")
	if valor == "" {
		valor = "9090"
	}
	numero, err := strconv.Atoi(valor)
	if err != nil || numero < 1 || numero > 65535 {
		return "", errors.New("GRPC_PORT debe ser un puerto entre 1 y 65535")
	}
	return valor, nil
}

func ejecutar(log *slog.Logger, args []string) error {
	port, err := puerto()
	if err != nil {
		return err
	}
	if len(args) > 0 {
		switch args[0] {
		case "healthcheck":
			return comprobarSalud("127.0.0.1:" + port)
		case "validar":
			return invocarValidacion(args[1:], port)
		default:
			return errors.New("uso: servidor [healthcheck | validar --medio ID --monto CENTAVOS]")
		}
	}
	if os.Getenv("PGPASSWORD") == "" {
		return errors.New("defina PGPASSWORD para el rol pagos_app")
	}
	configRabbit, err := mensajeria.ConfigDesdeEntorno()
	if err != nil {
		return err
	}
	config, err := pgxpool.ParseConfig("") // Variables PGHOST, PGPORT, PGDATABASE, PGUSER, PGPASSWORD y PGSSLMODE.
	if err != nil {
		return fmt.Errorf("configuración PostgreSQL inválida: %w", err)
	}
	config.MaxConns = 5
	config.ConnConfig.ConnectTimeout = 2 * time.Second
	ctx, detener := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer detener()
	pool, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		return fmt.Errorf("crear pool PostgreSQL: %w", err)
	}
	defer pool.Close()
	inicio, cancelar := context.WithTimeout(ctx, 30*time.Second)
	err = persistencia.Migrar(inicio, pool)
	cancelar()
	if err != nil {
		return fmt.Errorf("inicializar pagos_db: %w", err)
	}
	listener, err := net.Listen("tcp", ":"+port)
	if err != nil {
		return err
	}
	defer listener.Close()
	cobros := persistencia.Cobros{Pool: pool}
	trabajador := mensajeria.Trabajador{Config: configRabbit, Procesar: cobros.Procesar, Despachar: cobros.Despachar, Log: log}
	mensajeriaCtx, detenerMensajeria := context.WithCancel(ctx)
	finMensajeria := make(chan struct{})
	go func() { defer close(finMensajeria); trabajador.Run(mensajeriaCtx) }()
	defer func() { detenerMensajeria(); <-finMensajeria }()
	servidor := grpc.NewServer()
	pb.RegisterValidacionPagosServer(servidor, pagos.NuevoServicio(persistencia.Medios{Pool: pool}, log))
	healthpb.RegisterHealthServer(servidor, &salud.Servicio{Ping: pool.Ping})
	fin := make(chan error, 1)
	go func() { fin <- servidor.Serve(listener) }()
	log.Info("Servicio de pagos listo", "puerto", port, "base", config.ConnConfig.Database)
	select {
	case err = <-fin:
		return err
	case <-ctx.Done():
		log.Info("Deteniendo servicio de pagos")
		hecho := make(chan struct{})
		go func() { servidor.GracefulStop(); close(hecho) }()
		select {
		case <-hecho:
		case <-time.After(5 * time.Second):
			servidor.Stop()
		}
		return nil
	}
}

func comprobarSalud(direccion string) error {
	conexion, err := grpc.NewClient(direccion, grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		return err
	}
	defer conexion.Close()
	ctx, cancelar := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancelar()
	respuesta, err := healthpb.NewHealthClient(conexion).Check(ctx, &healthpb.HealthCheckRequest{Service: salud.ServicioPagos})
	if err != nil {
		return err
	}
	if respuesta.GetStatus() != healthpb.HealthCheckResponse_SERVING {
		return errors.New("servicio de pagos no saludable")
	}
	return nil
}

// Cliente real para reproducir el contrato sin instalar grpcurl ni protoc en el host.
func invocarValidacion(args []string, port string) error {
	opciones := flag.NewFlagSet("validar", flag.ContinueOnError)
	medio := opciones.String("medio", "", "identificador del medio de pago")
	monto := opciones.Int64("monto", -1, "monto en centavos")
	direccion := opciones.String("direccion", "127.0.0.1:"+port, "destino gRPC")
	correlacion := opciones.String("correlation-id", "", "identificador de correlación")
	if err := opciones.Parse(args); err != nil {
		return err
	}
	conexion, err := grpc.NewClient(*direccion, grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		return err
	}
	defer conexion.Close()
	ctx, cancelar := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancelar()
	respuesta, err := pb.NewValidacionPagosClient(conexion).ValidarMedioPago(ctx,
		&pb.ValidarMedioPagoRequest{MedioPagoId: *medio, MontoCentavos: *monto, CorrelationId: *correlacion})
	if err != nil {
		return err
	}
	json, err := (protojson.MarshalOptions{EmitUnpopulated: true}).Marshal(respuesta)
	if err != nil {
		return err
	}
	fmt.Println(string(json))
	return nil
}
