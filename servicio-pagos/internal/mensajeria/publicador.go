package mensajeria

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"time"

	amqp "github.com/rabbitmq/amqp091-go"
)

var ErrPublicacion = errors.New("publicación sin confirmación de entrega a una cola")

type Publicador struct {
	canal     *amqp.Channel
	devueltos <-chan amqp.Return
	mu        sync.Mutex
}

func NuevoPublicador(ch *amqp.Channel) (*Publicador, error) {
	if err := ch.Confirm(false); err != nil {
		return nil, err
	}
	return &Publicador{canal: ch, devueltos: ch.NotifyReturn(make(chan amqp.Return, 1))}, nil
}

func (p *Publicador) Publicar(ctx context.Context, exchange, clave string, cuerpo []byte, messageID string, headers map[string]any) error {
	// Una publicación pendiente por canal: cada basic.return corresponde a esta confirmación.
	p.mu.Lock()
	defer p.mu.Unlock()
	ctx, cancelar := context.WithTimeout(ctx, 5*time.Second)
	defer cancelar()
	confirmacion, err := p.canal.PublishWithDeferredConfirmWithContext(ctx, exchange, clave, true, false, amqp.Publishing{
		Body: cuerpo, MessageId: messageID, ContentType: "application/json", DeliveryMode: amqp.Persistent,
		Headers: amqp.Table(headers),
	})
	if err != nil {
		return fmt.Errorf("%w: %v", ErrPublicacion, err)
	}
	ack, err := confirmacion.WaitContext(ctx)
	if err != nil {
		return fmt.Errorf("%w: %v", ErrPublicacion, err)
	}
	if !ack {
		return fmt.Errorf("%w: el broker rechazó el mensaje", ErrPublicacion)
	}
	// RabbitMQ entrega basic.return antes del basic.ack para un mensaje mandatory sin ruta.
	select {
	case devuelto, abierto := <-p.devueltos:
		if !abierto {
			return fmt.Errorf("%w: canal cerrado", ErrPublicacion)
		}
		return fmt.Errorf("%w: %s (%s)", ErrPublicacion, devuelto.ReplyText, clave)
	default:
		return nil
	}
}
