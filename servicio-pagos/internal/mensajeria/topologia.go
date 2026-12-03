package mensajeria

import amqp "github.com/rabbitmq/amqp091-go"

const (
	Exchange         = "saga.exchange"
	ExchangeDLX      = "saga.dlx"
	ColaPagos        = "pagos.comandos"
	RetardoReintento = 5000
	MaximoReintentos = 3
)

// DeclararTopologia replica los mismos nombres, bindings y argumentos de Spring AMQP.
func DeclararTopologia(ch *amqp.Channel) error {
	for nombre, tipo := range map[string]string{Exchange: "topic", ExchangeDLX: "direct"} {
		if err := ch.ExchangeDeclare(nombre, tipo, true, false, false, false, nil); err != nil {
			return err
		}
	}
	for _, cola := range []struct {
		nombre   string
		patrones []string
	}{
		{"inventario.comandos", []string{"inventario.comando.*"}},
		{ColaPagos, []string{"pago.comando.*"}},
		{"pedidos.eventos", []string{"inventario.evento.*", "pago.evento.*"}},
	} {
		if _, err := ch.QueueDeclare(cola.nombre, true, false, false, false, amqp.Table{
			"x-dead-letter-exchange": ExchangeDLX, "x-dead-letter-routing-key": cola.nombre,
		}); err != nil {
			return err
		}
		if _, err := ch.QueueDeclare(cola.nombre+".retry", true, false, false, false, amqp.Table{
			"x-message-ttl": int32(RetardoReintento), "x-dead-letter-exchange": "", "x-dead-letter-routing-key": cola.nombre,
		}); err != nil {
			return err
		}
		if _, err := ch.QueueDeclare(cola.nombre+".dlq", true, false, false, false, nil); err != nil {
			return err
		}
		for _, patron := range cola.patrones {
			if err := ch.QueueBind(cola.nombre, patron, Exchange, false, nil); err != nil {
				return err
			}
		}
		if err := ch.QueueBind(cola.nombre+".dlq", cola.nombre, ExchangeDLX, false, nil); err != nil {
			return err
		}
	}
	return nil
}
