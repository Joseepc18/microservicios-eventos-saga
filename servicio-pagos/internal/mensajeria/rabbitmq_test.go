package mensajeria

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/internal/eventos"
	"github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/internal/persistencia"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	amqp "github.com/rabbitmq/amqp091-go"
)

type administracion struct {
	base, usuario, clave string
	cliente              *http.Client
}

func (a administracion) api(t *testing.T, metodo, ruta string, datos any, salida any) {
	t.Helper()
	var cuerpo io.Reader
	if datos != nil {
		b, err := json.Marshal(datos)
		if err != nil {
			t.Fatal(err)
		}
		cuerpo = bytes.NewReader(b)
	}
	req, err := http.NewRequest(metodo, a.base+ruta, cuerpo)
	if err != nil {
		t.Fatal(err)
	}
	req.SetBasicAuth(a.usuario, a.clave)
	req.Header.Set("Content-Type", "application/json")
	respuesta, err := a.cliente.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer respuesta.Body.Close()
	if respuesta.StatusCode < 200 || respuesta.StatusCode >= 300 {
		b, _ := io.ReadAll(io.LimitReader(respuesta.Body, 4096))
		t.Fatalf("RabbitMQ %s %s: %d %s", metodo, ruta, respuesta.StatusCode, b)
	}
	if salida != nil {
		if err := json.NewDecoder(respuesta.Body).Decode(salida); err != nil {
			t.Fatal(err)
		}
	}
}

func brokerPrueba(t *testing.T) (Config, *amqp.Connection, administracion, string) {
	t.Helper()
	if os.Getenv("PAGOS_TEST_RABBITMQ") != "1" {
		t.Skip("RabbitMQ opcional: PAGOS_TEST_RABBITMQ=1")
	}
	config, err := ConfigDesdeEntorno()
	if err != nil {
		t.Fatal(err)
	}
	uri, err := amqp.ParseURI(config.URL)
	if err != nil {
		t.Fatal(err)
	}
	admin := administracion{base: "http://" + net.JoinHostPort(uri.Host, "15672"), usuario: uri.Username, clave: uri.Password, cliente: &http.Client{Timeout: 5 * time.Second}}
	vhost := "pruebas-pagos-" + uuid.NewString()
	admin.api(t, "PUT", "/api/vhosts/"+url.PathEscape(vhost), map[string]any{}, nil)
	t.Cleanup(func() { admin.api(t, "DELETE", "/api/vhosts/"+url.PathEscape(vhost), nil, nil) })
	admin.api(t, "PUT", "/api/permissions/"+url.PathEscape(vhost)+"/"+url.PathEscape(uri.Username), map[string]string{"configure": ".*", "write": ".*", "read": ".*"}, nil)
	uri.Vhost = vhost
	config.URL = uri.String()
	ctx, cancelar := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancelar()
	conexion, err := conectar(ctx, config)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conexion.CloseDeadline(time.Now().Add(time.Second)) })
	return config, conexion, admin, vhost
}

func esperarPrueba(t *testing.T, limite time.Duration, condicion func() bool) {
	t.Helper()
	ctx, cancelar := context.WithTimeout(context.Background(), limite)
	defer cancelar()
	for !condicion() {
		if !esperar(ctx, 30*time.Millisecond) {
			t.Fatal("no se alcanzó el resultado esperado antes del timeout")
		}
	}
}

func TestRabbitMQTopologiaYPublicacionConfirmada(t *testing.T) {
	_, conexion, admin, vhost := brokerPrueba(t)
	ch, err := conexion.Channel()
	if err != nil {
		t.Fatal(err)
	}
	if err := DeclararTopologia(ch); err != nil {
		t.Fatal(err)
	}
	// Declararla otra vez debe ser compatible con las mismas propiedades y argumentos.
	if err := DeclararTopologia(ch); err != nil {
		t.Fatal(err)
	}
	for _, nombre := range []string{"inventario.comandos", ColaPagos, "pedidos.eventos"} {
		for _, sufijo := range []string{"", ".retry", ".dlq"} {
			var cola struct {
				Durable    bool
				AutoDelete bool `json:"auto_delete"`
				Exclusive  bool
				Type       string
				Arguments  map[string]any
			}
			admin.api(t, "GET", "/api/queues/"+url.PathEscape(vhost)+"/"+url.PathEscape(nombre+sufijo), nil, &cola)
			if !cola.Durable || cola.AutoDelete || cola.Exclusive || cola.Type != "classic" {
				t.Fatalf("cola incorrecta: %+v", cola)
			}
			// RabbitMQ 4.4 expone el tipo efectivo aunque la declaración use el predeterminado.
			if tipo, existe := cola.Arguments["x-queue-type"]; existe {
				if tipo != "classic" {
					t.Fatalf("tipo de cola inesperado: %v", tipo)
				}
				delete(cola.Arguments, "x-queue-type")
			}
			esperados := map[string]any{}
			if sufijo == "" {
				esperados = map[string]any{"x-dead-letter-exchange": ExchangeDLX, "x-dead-letter-routing-key": nombre}
			}
			if sufijo == ".retry" {
				esperados = map[string]any{"x-message-ttl": float64(5000), "x-dead-letter-exchange": "", "x-dead-letter-routing-key": nombre}
			}
			a, _ := json.Marshal(cola.Arguments)
			b, _ := json.Marshal(esperados)
			if !bytes.Equal(a, b) {
				t.Fatalf("argumentos %s: %s esperado %s", nombre+sufijo, a, b)
			}
		}
	}
	pub, err := NuevoPublicador(ch)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancelar := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancelar()
	if err := pub.Publicar(ctx, Exchange, "sin.ruta", []byte(`{}`), uuid.NewString(), nil); !errors.Is(err, ErrPublicacion) {
		t.Fatalf("un ACK sin ruta no es éxito: %v", err)
	}
	_, cuerpo, _ := eventos.Nuevo(eventos.ProcesarPago, uuid.NewString(), map[string]any{"pedidoId": 1, "medioPagoId": "mp", "montoCentavos": 1})
	id := uuid.NewString()
	if err := pub.Publicar(ctx, Exchange, eventos.ProcesarPago, cuerpo, id, nil); err != nil {
		t.Fatal(err)
	}
	var entrega amqp.Delivery
	esperarPrueba(t, 5*time.Second, func() bool {
		var ok bool
		entrega, ok, err = ch.Get(ColaPagos, false)
		if err != nil {
			t.Fatal(err)
		}
		return ok
	})
	if entrega.MessageId != id || entrega.ContentType != "application/json" || entrega.DeliveryMode != amqp.Persistent || !bytes.Equal(entrega.Body, cuerpo) {
		t.Fatalf("propiedades perdidas: %+v", entrega)
	}
	if err := entrega.Ack(false); err != nil {
		t.Fatal(err)
	}
}

func baseTrabajador(t *testing.T) *pgxpool.Pool {
	t.Helper()
	if os.Getenv("PAGOS_TEST_POSTGRES") != "1" {
		t.Skip("PostgreSQL opcional: PAGOS_TEST_POSTGRES=1")
	}
	ctx, cancelar := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancelar()
	config, err := pgxpool.ParseConfig("")
	if err != nil {
		t.Fatal(err)
	}
	admin, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		t.Fatal(err)
	}
	nombre := "pruebas_pagos_" + strings.ReplaceAll(uuid.NewString(), "-", "")
	esquema := pgx.Identifier{nombre}.Sanitize()
	if _, err := admin.Exec(ctx, "CREATE SCHEMA "+esquema); err != nil {
		admin.Close()
		t.Fatal(err)
	}
	t.Cleanup(func() {
		ctx, cancelar := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancelar()
		if _, err := admin.Exec(ctx, "DROP SCHEMA "+esquema+" CASCADE"); err != nil {
			t.Error(err)
		}
		admin.Close()
	})
	config.ConnConfig.RuntimeParams["search_path"] = nombre
	pool, err := pgxpool.NewWithConfig(ctx, config)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(pool.Close)
	if err := persistencia.Migrar(ctx, pool); err != nil {
		t.Fatal(err)
	}
	return pool
}

func TestRabbitMQCobrosReintentosDLQYReconexion(t *testing.T) {
	config, conexion, admin, vhost := brokerPrueba(t)
	pool := baseTrabajador(t)
	repo := persistencia.Cobros{Pool: pool}
	ch, err := conexion.Channel()
	if err != nil {
		t.Fatal(err)
	}
	if err := DeclararTopologia(ch); err != nil {
		t.Fatal(err)
	}
	pub, err := NuevoPublicador(ch)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancelar := context.WithCancel(context.Background())
	fin := make(chan struct{})
	trabajador := Trabajador{Config: config, Procesar: func(ctx context.Context, c eventos.Comando) error {
		if c.PedidoID == 99 {
			return errors.New("fallo persistente de prueba")
		}
		return repo.Procesar(ctx, c)
	}, Despachar: repo.Despachar, Log: loggerPrueba()}
	go func() { defer close(fin); trabajador.Run(ctx) }()
	t.Cleanup(func() {
		cancelar()
		select {
		case <-fin:
		case <-time.After(8 * time.Second):
			t.Error("el trabajador no se detuvo")
		}
	})
	publicar := func(pedido int64, medio string) (eventos.Sobre, []byte) {
		sobre, cuerpo, err := eventos.Nuevo(eventos.ProcesarPago, uuid.NewString(), map[string]any{"pedidoId": pedido, "medioPagoId": medio, "montoCentavos": 1250})
		if err != nil {
			t.Fatal(err)
		}
		if err := pub.Publicar(ctx, Exchange, eventos.ProcesarPago, cuerpo, sobre.EventID, nil); err != nil {
			t.Fatal(err)
		}
		return sobre, cuerpo
	}
	contar := func(sql string, args ...any) int64 {
		var n int64
		if err := pool.QueryRow(ctx, sql, args...).Scan(&n); err != nil {
			t.Fatal(err)
		}
		return n
	}
	recibir := func(cola string, limite time.Duration) amqp.Delivery {
		var d amqp.Delivery
		esperarPrueba(t, limite, func() bool {
			var ok bool
			var err error
			d, ok, err = ch.Get(cola, false)
			if err != nil {
				t.Fatal(err)
			}
			return ok
		})
		if err := d.Ack(false); err != nil {
			t.Fatal(err)
		}
		return d
	}
	verificarEvento := func(d amqp.Delivery, original eventos.Sobre, tipo string) {
		var respuesta eventos.Sobre
		if err := json.Unmarshal(d.Body, &respuesta); err != nil {
			t.Fatal(err)
		}
		if respuesta.Tipo != tipo || respuesta.CorrelationID != original.CorrelationID || d.MessageId != respuesta.EventID || d.DeliveryMode != amqp.Persistent {
			t.Fatalf("evento incompatible: %s", d.Body)
		}
	}
	original, cuerpo := publicar(1, "mp-demo-1")
	verificarEvento(recibir("pedidos.eventos", 10*time.Second), original, eventos.PagoAprobado)
	if err := pub.Publicar(ctx, Exchange, eventos.ProcesarPago, cuerpo, original.EventID, nil); err != nil {
		t.Fatal(err)
	}
	repetido, _ := publicar(1, "mp-demo-1")
	esperarPrueba(t, 5*time.Second, func() bool {
		return contar("SELECT count(*) FROM mensaje_procesado WHERE event_id=$1", repetido.EventID) == 1
	})
	if contar("SELECT count(*) FROM cobro") != 1 || contar("SELECT count(*) FROM outbox") != 1 || contar("SELECT saldo_centavos FROM medio_pago WHERE id='mp-demo-1'") != 4998750 {
		t.Fatal("el duplicado cobró dos veces")
	}
	original, _ = publicar(2, "mp-sin-saldo")
	verificarEvento(recibir("pedidos.eventos", 10*time.Second), original, eventos.PagoRechazado)
	if contar("SELECT saldo_centavos FROM medio_pago WHERE id='mp-sin-saldo'") != 0 {
		t.Fatal("rechazo modificó saldo")
	}
	original, _ = publicar(3, "mp-fallo-transitorio")
	verificarEvento(recibir("pedidos.eventos", 20*time.Second), original, eventos.PagoAprobado)
	if contar("SELECT fallos FROM intento_cobro WHERE pedido_id=3") != 2 || contar("SELECT saldo_centavos FROM medio_pago WHERE id='mp-fallo-transitorio'") != 4998750 {
		t.Fatal("reintentos no convergieron sin duplicados")
	}
	if err := pub.Publicar(ctx, Exchange, eventos.ProcesarPago, []byte(`{"malformado":true}`), uuid.NewString(), nil); err != nil {
		t.Fatal(err)
	}
	if d := recibir(ColaPagos+".dlq", 5*time.Second); !bytes.Contains(d.Body, []byte("malformado")) {
		t.Fatal("DLQ equivocada")
	}
	original, _ = publicar(99, "mp-demo-1")
	descartado := recibir(ColaPagos+".dlq", 25*time.Second)
	if descartado.MessageId != original.EventID {
		t.Fatal("el reintento cambió de identificador")
	}
	if n, ok := intentosPrevios(descartado.Headers); !ok || n != MaximoReintentos {
		t.Fatalf("reintentos=%d %v", n, ok)
	}
	if contar("SELECT count(*) FROM cobro WHERE pedido_id=99") != 0 {
		t.Fatal("fallo persistente creó un cobro")
	}
	// Fuerza la pérdida de la conexión del consumidor, sin tocar el broker ni otros vhosts.
	var consumidores []struct {
		Channel struct {
			Connection string `json:"connection_name"`
		} `json:"channel_details"`
	}
	admin.api(t, "GET", "/api/consumers/"+url.PathEscape(vhost), nil, &consumidores)
	if len(consumidores) != 1 {
		t.Fatalf("consumidores=%d", len(consumidores))
	}
	admin.api(t, "DELETE", "/api/connections/"+url.PathEscape(consumidores[0].Channel.Connection), nil, nil)
	original, _ = publicar(4, "mp-demo-1")
	verificarEvento(recibir("pedidos.eventos", 12*time.Second), original, eventos.PagoAprobado)
	if contar("SELECT count(*) FROM cobro WHERE pedido_id=4") != 1 {
		t.Fatal("no reconectó")
	}
	esperarPrueba(t, 5*time.Second, func() bool { return contar("SELECT count(*) FROM outbox WHERE enviado_en IS NULL") == 0 })
	t.Log(fmt.Sprintf("Cobros, duplicados, rechazo, dos fallos, tres reintentos, DLQ y reconexión verificados en %s", vhost))
}
