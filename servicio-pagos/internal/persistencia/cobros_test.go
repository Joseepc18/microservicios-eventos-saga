package persistencia

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"sync"
	"testing"

	"github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/internal/eventos"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
)

func prepararCobros(t *testing.T) (*pgxpool.Pool, Cobros) {
	t.Helper()
	pool := baseDePrueba(t)
	if err := Migrar(context.Background(), pool); err != nil {
		t.Fatal(err)
	}
	return pool, Cobros{Pool: pool}
}

func comandoCobro(t *testing.T, pedido int64, medio string, monto int64) eventos.Comando {
	t.Helper()
	_, cuerpo, err := eventos.Nuevo(eventos.ProcesarPago, uuid.NewString(), map[string]any{
		"pedidoId": pedido, "medioPagoId": medio, "montoCentavos": monto,
	})
	if err != nil {
		t.Fatal(err)
	}
	comando, err := eventos.Decodificar(cuerpo)
	if err != nil {
		t.Fatal(err)
	}
	return comando
}

func escalar(t *testing.T, pool *pgxpool.Pool, sql string, args ...any) int64 {
	t.Helper()
	var valor int64
	if err := pool.QueryRow(context.Background(), sql, args...).Scan(&valor); err != nil {
		t.Fatal(err)
	}
	return valor
}

func TestPostgresCobroIdempotentePorMensajeYPedido(t *testing.T) {
	pool, repo := prepararCobros(t)
	ctx := context.Background()
	comando := comandoCobro(t, 1, "mp-demo-1", 1250)
	for range 2 {
		if err := repo.Procesar(ctx, comando); err != nil {
			t.Fatal(err)
		}
	}
	repetido := comando
	repetido.EventID = uuid.NewString()
	if err := repo.Procesar(ctx, repetido); err != nil {
		t.Fatal(err)
	}
	if saldo := escalar(t, pool, "SELECT saldo_centavos FROM medio_pago WHERE id='mp-demo-1'"); saldo != 4998750 {
		t.Fatalf("saldo=%d", saldo)
	}
	for _, tabla := range []string{"cobro", "outbox"} {
		if n := escalar(t, pool, "SELECT count(*) FROM "+tabla); n != 1 {
			t.Fatalf("%s=%d", tabla, n)
		}
	}
	if n := escalar(t, pool, "SELECT count(*) FROM mensaje_procesado"); n != 2 {
		t.Fatalf("procesados=%d", n)
	}
	var cuerpo string
	if err := pool.QueryRow(ctx, "SELECT cuerpo FROM outbox").Scan(&cuerpo); err != nil {
		t.Fatal(err)
	}
	var respuesta eventos.Sobre
	if err := json.Unmarshal([]byte(cuerpo), &respuesta); err != nil {
		t.Fatal(err)
	}
	if respuesta.Tipo != eventos.PagoAprobado || respuesta.CorrelationID != comando.CorrelationID || respuesta.EventID == comando.EventID {
		t.Fatalf("sobre=%+v", respuesta)
	}
	var datos map[string]int64
	if err := json.Unmarshal(respuesta.Datos, &datos); err != nil || datos["pedidoId"] != 1 || datos["cobroId"] <= 0 {
		t.Fatalf("datos=%s %v", respuesta.Datos, err)
	}
}

func TestPostgresRechazosNoCambianSaldo(t *testing.T) {
	pool, repo := prepararCobros(t)
	ctx := context.Background()
	for i, caso := range []struct {
		medio  string
		monto  int64
		motivo string
	}{
		{"mp-sin-saldo", 1250, "Saldo insuficiente"}, {"mp-inactivo", 1250, "Medio de pago inactivo"},
		{"mp-inexistente", 1250, "Medio de pago inexistente"}, {"mp-demo-1", 1000001, "Monto superior al límite por operación"},
	} {
		comando := comandoCobro(t, int64(i+1), caso.medio, caso.monto)
		if err := repo.Procesar(ctx, comando); err != nil {
			t.Fatal(err)
		}
		var estado, motivo, tipo string
		if err := pool.QueryRow(ctx, "SELECT estado, motivo FROM cobro WHERE pedido_id=$1", comando.PedidoID).Scan(&estado, &motivo); err != nil {
			t.Fatal(err)
		}
		if err := pool.QueryRow(ctx, "SELECT tipo FROM outbox WHERE correlation_id=$1", comando.CorrelationID).Scan(&tipo); err != nil {
			t.Fatal(err)
		}
		if estado != "RECHAZADO" || motivo != caso.motivo || tipo != eventos.PagoRechazado {
			t.Fatalf("%s %s %s", estado, motivo, tipo)
		}
	}
	if n := escalar(t, pool, "SELECT sum(saldo_centavos) FROM medio_pago"); n != 15000000 {
		t.Fatalf("saldo alterado: %d", n)
	}
}

func TestPostgresCobrosConcurrentes(t *testing.T) {
	pool, repo := prepararCobros(t)
	ctx := context.Background()
	comando := comandoCobro(t, 1, "mp-demo-1", 1250)
	errores := make(chan error, 12)
	var grupo sync.WaitGroup
	for i := range 12 {
		copia := comando
		if i%2 == 1 {
			copia.EventID = uuid.NewString()
		}
		grupo.Go(func() { errores <- repo.Procesar(ctx, copia) })
	}
	grupo.Wait()
	close(errores)
	for err := range errores {
		if err != nil {
			t.Fatal(err)
		}
	}
	if n := escalar(t, pool, "SELECT count(*) FROM cobro"); n != 1 {
		t.Fatalf("cobros=%d", n)
	}
	if saldo := escalar(t, pool, "SELECT saldo_centavos FROM medio_pago WHERE id='mp-demo-1'"); saldo != 4998750 {
		t.Fatalf("saldo=%d", saldo)
	}
	if _, err := pool.Exec(ctx, "UPDATE medio_pago SET saldo_centavos=100 WHERE id='mp-demo-1'"); err != nil {
		t.Fatal(err)
	}
	errores = make(chan error, 2)
	for _, id := range []int64{2, 3} {
		copia := comandoCobro(t, id, "mp-demo-1", 80)
		grupo.Go(func() { errores <- repo.Procesar(ctx, copia) })
	}
	grupo.Wait()
	close(errores)
	for err := range errores {
		if err != nil {
			t.Fatal(err)
		}
	}
	if n := escalar(t, pool, "SELECT count(*) FROM cobro WHERE pedido_id IN (2,3) AND estado='APROBADO'"); n != 1 {
		t.Fatalf("aprobados=%d", n)
	}
	if saldo := escalar(t, pool, "SELECT saldo_centavos FROM medio_pago WHERE id='mp-demo-1'"); saldo != 20 {
		t.Fatalf("sobregiro: %d", saldo)
	}
}

func TestPostgresDosFallosTransitoriosPersistenPorPedido(t *testing.T) {
	pool, repo := prepararCobros(t)
	comando := comandoCobro(t, 1, "mp-fallo-transitorio", 1250)
	ctx := context.Background()
	for range 2 {
		if err := repo.Procesar(ctx, comando); !errors.Is(err, eventos.ErrTransitorioSimulado) {
			t.Fatal(err)
		}
		for _, tabla := range []string{"cobro", "outbox", "mensaje_procesado"} {
			if n := escalar(t, pool, "SELECT count(*) FROM "+tabla); n != 0 {
				t.Fatalf("un fallo dejó %s=%d", tabla, n)
			}
		}
	}
	if n := escalar(t, pool, "SELECT fallos FROM intento_cobro WHERE pedido_id=1"); n != 2 {
		t.Fatalf("fallos=%d", n)
	}
	// Una instancia nueva obtiene el progreso desde PostgreSQL, no desde memoria.
	if err := (Cobros{Pool: pool}).Procesar(ctx, comando); err != nil {
		t.Fatal(err)
	}
	if err := repo.Procesar(ctx, comando); err != nil {
		t.Fatal(err)
	}
	if saldo := escalar(t, pool, "SELECT saldo_centavos FROM medio_pago WHERE id='mp-fallo-transitorio'"); saldo != 4998750 {
		t.Fatalf("saldo=%d", saldo)
	}
}

func TestPostgresFalloOutboxRevierteTodoElCobro(t *testing.T) {
	pool, repo := prepararCobros(t)
	ctx := context.Background()
	_, err := pool.Exec(ctx, `CREATE FUNCTION fallar_outbox() RETURNS trigger LANGUAGE plpgsql AS $$
		BEGIN RAISE EXCEPTION 'fallo de prueba'; END $$;
		CREATE TRIGGER fallo_outbox BEFORE INSERT ON outbox FOR EACH ROW EXECUTE FUNCTION fallar_outbox();`)
	if err != nil {
		t.Fatal(err)
	}
	comando := comandoCobro(t, 1, "mp-demo-1", 1250)
	if err := repo.Procesar(ctx, comando); err == nil {
		t.Fatal("el fallo no se propagó")
	}
	for _, tabla := range []string{"cobro", "mensaje_procesado", "outbox"} {
		if n := escalar(t, pool, "SELECT count(*) FROM "+tabla); n != 0 {
			t.Fatalf("se confirmó %s", tabla)
		}
	}
	if saldo := escalar(t, pool, "SELECT saldo_centavos FROM medio_pago WHERE id='mp-demo-1'"); saldo != 5000000 {
		t.Fatalf("saldo=%d", saldo)
	}
	if _, err := pool.Exec(ctx, "DROP TRIGGER fallo_outbox ON outbox"); err != nil {
		t.Fatal(err)
	}
	if err := repo.Procesar(ctx, comando); err != nil {
		t.Fatal(err)
	}
}

type publicadorFunc func(context.Context, string, string, []byte, string, map[string]any) error

func (p publicadorFunc) Publicar(ctx context.Context, exchange, clave string, cuerpo []byte, id string, headers map[string]any) error {
	return p(ctx, exchange, clave, cuerpo, id, headers)
}

func TestPostgresOutboxSoloMarcaTrasConfirmacion(t *testing.T) {
	pool, repo := prepararCobros(t)
	ctx := context.Background()
	if err := repo.Procesar(ctx, comandoCobro(t, 1, "mp-demo-1", 1250)); err != nil {
		t.Fatal(err)
	}
	fallo := errors.New("broker caído o mensaje sin ruta")
	err := repo.Despachar(ctx, publicadorFunc(func(context.Context, string, string, []byte, string, map[string]any) error { return fallo }))
	if !errors.Is(err, fallo) || escalar(t, pool, "SELECT count(*) FROM outbox WHERE enviado_en IS NULL") != 1 {
		t.Fatal("se perdió el mensaje pendiente")
	}
	// Publicado pero sin poder guardar la marca: al reintentar debe salir el mismo eventId y cuerpo.
	_, err = pool.Exec(ctx, `CREATE FUNCTION fallar_marca() RETURNS trigger LANGUAGE plpgsql AS $$
		BEGIN RAISE EXCEPTION 'fallo al marcar'; END $$;
		CREATE TRIGGER fallo_marca BEFORE UPDATE ON outbox FOR EACH ROW EXECUTE FUNCTION fallar_marca();`)
	if err != nil {
		t.Fatal(err)
	}
	var ids []string
	var cuerpos [][]byte
	publicador := publicadorFunc(func(_ context.Context, exchange, clave string, cuerpo []byte, id string, _ map[string]any) error {
		if exchange != "saga.exchange" || clave != eventos.PagoAprobado {
			t.Errorf("destino %s %s", exchange, clave)
		}
		ids = append(ids, id)
		cuerpos = append(cuerpos, bytes.Clone(cuerpo))
		return nil
	})
	if err := repo.Despachar(ctx, publicador); err == nil {
		t.Fatal("se esperaba fallo al marcar")
	}
	if _, err := pool.Exec(ctx, "DROP TRIGGER fallo_marca ON outbox"); err != nil {
		t.Fatal(err)
	}
	if err := repo.Despachar(ctx, publicador); err != nil {
		t.Fatal(err)
	}
	if len(ids) != 2 || ids[0] != ids[1] || !bytes.Equal(cuerpos[0], cuerpos[1]) {
		t.Fatal("se modificó el mensaje al reenviarlo")
	}
	if escalar(t, pool, "SELECT count(*) FROM outbox WHERE enviado_en IS NULL") != 0 {
		t.Fatal("no se marcó el confirmado")
	}
}

func TestPostgresOutboxOmiteFilasBloqueadas(t *testing.T) {
	pool, repo := prepararCobros(t)
	ctx := context.Background()
	for _, pedido := range []int64{1, 2} {
		if err := repo.Procesar(ctx, comandoCobro(t, pedido, "mp-demo-1", 1250)); err != nil {
			t.Fatal(err)
		}
	}
	tx, err := pool.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer cerrarTransaccion(tx)
	if _, err := tx.Exec(ctx, "SELECT id FROM outbox ORDER BY id LIMIT 1 FOR UPDATE"); err != nil {
		t.Fatal(err)
	}
	publicados := 0
	p := publicadorFunc(func(context.Context, string, string, []byte, string, map[string]any) error { publicados++; return nil })
	if err := repo.Despachar(ctx, p); err != nil {
		t.Fatal(err)
	}
	if publicados != 1 {
		t.Fatalf("no omitió la fila bloqueada: %d", publicados)
	}
	if err := tx.Rollback(ctx); err != nil {
		t.Fatal(err)
	}
	if err := repo.Despachar(ctx, p); err != nil || publicados != 2 {
		t.Fatalf("publicados=%d %v", publicados, err)
	}
}
