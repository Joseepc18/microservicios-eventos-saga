package mensajeria

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"os"
	"strconv"
	"sync"
	"time"

	"github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/internal/eventos"
	amqp "github.com/rabbitmq/amqp091-go"
)

type Config struct{ URL string }

func ConfigDesdeEntorno() (Config, error) {
	host := os.Getenv("RABBITMQ_HOST")
	if host == "" {
		host = "rabbitmq"
	}
	usuario := os.Getenv("RABBITMQ_USER")
	if usuario == "" {
		usuario = "saga"
	}
	clave := os.Getenv("RABBITMQ_PASSWORD")
	if clave == "" {
		return Config{}, errors.New("defina RABBITMQ_PASSWORD para la mensajería de pagos")
	}
	puerto := 5672
	if valor := os.Getenv("RABBITMQ_PORT"); valor != "" {
		var err error
		puerto, err = strconv.Atoi(valor)
		if err != nil || puerto < 1 || puerto > 65535 {
			return Config{}, errors.New("RABBITMQ_PORT inválido")
		}
	}
	return Config{URL: (amqp.URI{Scheme: "amqp", Host: host, Port: puerto, Username: usuario, Password: clave, Vhost: "/"}).String()}, nil
}

func conectar(ctx context.Context, config Config) (*amqp.Connection, error) {
	var socket net.Conn
	conexion, err := amqp.DialConfig(config.URL, amqp.Config{
		Heartbeat: 10 * time.Second,
		Dial: func(red, direccion string) (net.Conn, error) {
			var err error
			socket, err = (&net.Dialer{Timeout: 2 * time.Second}).DialContext(ctx, red, direccion)
			if err == nil {
				err = socket.SetDeadline(time.Now().Add(5 * time.Second))
			}
			return socket, err
		},
	})
	if err != nil {
		return nil, err
	}
	if err = socket.SetDeadline(time.Time{}); err != nil {
		_ = conexion.CloseDeadline(time.Now().Add(time.Second))
		return nil, err
	}
	return conexion, nil
}

type Trabajador struct {
	Config    Config
	Procesar  Procesar
	Despachar func(context.Context, eventos.Publicador) error
	Log       *slog.Logger
}

// Run se ejecuta aparte del servidor gRPC y reconstruye conexión, canales y topología.
func (t Trabajador) Run(ctx context.Context) {
	for ctx.Err() == nil {
		if err := t.sesion(ctx); err != nil && ctx.Err() == nil {
			t.Log.Warn("RabbitMQ no disponible; se reconectará", "error", err)
		}
		if !esperar(ctx, 2*time.Second) {
			return
		}
	}
}

func (t Trabajador) sesion(ctx context.Context) error {
	ctx, cancelar := context.WithCancel(ctx)
	defer cancelar()
	conexion, err := conectar(ctx, t.Config)
	if err != nil {
		return err
	}
	var grupo sync.WaitGroup
	defer func() { cancelar(); _ = conexion.CloseDeadline(time.Now().Add(time.Second)); grupo.Wait() }()
	dejarDeCerrar := context.AfterFunc(ctx, func() { _ = conexion.CloseDeadline(time.Now().Add(time.Second)) })
	defer dejarDeCerrar()
	consumo, err := conexion.Channel()
	if err != nil {
		return err
	}
	if err = DeclararTopologia(consumo); err != nil {
		return err
	}
	if err = consumo.Qos(1, 0, false); err != nil {
		return err
	}
	canalReintento, err := conexion.Channel()
	if err != nil {
		return err
	}
	reintentos, err := NuevoPublicador(canalReintento)
	if err != nil {
		return err
	}
	canalOutbox, err := conexion.Channel()
	if err != nil {
		return err
	}
	outbox, err := NuevoPublicador(canalOutbox)
	if err != nil {
		return err
	}
	entregas, err := consumo.Consume(ColaPagos, "", false, false, false, false, nil)
	if err != nil {
		return err
	}
	cerrado := conexion.NotifyClose(make(chan *amqp.Error, 1))
	fallosOutbox := make(chan error, 1)
	grupo.Go(func() {
		for ctx.Err() == nil {
			if err := t.Despachar(ctx, outbox); err != nil && ctx.Err() == nil {
				t.Log.Warn("Outbox conserva mensajes pendientes", "error", err)
				if errors.Is(err, ErrPublicacion) {
					fallosOutbox <- err
					return
				}
			}
			if !esperar(ctx, time.Second) {
				return
			}
		}
	})
	t.Log.Info("Mensajería de pagos conectada", "cola", ColaPagos)
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case err := <-cerrado:
			return fmt.Errorf("conexión AMQP cerrada: %v", err)
		case err := <-fallosOutbox:
			return err
		case entrega, ok := <-entregas:
			if !ok {
				return errors.New("consumidor AMQP cerrado")
			}
			if err := atender(ctx, entrega, t.Procesar, reintentos, t.Log, 5*time.Second); err != nil {
				return err
			}
		}
	}
}
