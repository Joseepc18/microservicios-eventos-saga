package persistencia

import (
	"context"
	"errors"
	"fmt"
	"os"
	"sync"
	"testing"
	"time"

	"github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos/internal/pagos"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// Cada prueba usa un esquema temporal en pagos_db, nunca altera los datos de la aplicación.
func baseDePrueba(t *testing.T) *pgxpool.Pool {
	t.Helper()
	if os.Getenv("PAGOS_TEST_POSTGRES") != "1" {
		t.Skip("PostgreSQL opcional: definir PAGOS_TEST_POSTGRES=1 y las variables PG*")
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
	nombre := fmt.Sprintf("pruebas_pagos_%d", time.Now().UnixNano())
	esquema := pgx.Identifier{nombre}.Sanitize()
	if _, err := admin.Exec(ctx, "CREATE SCHEMA "+esquema); err != nil {
		admin.Close()
		t.Fatal(err)
	}
	t.Cleanup(func() {
		limpieza, detener := context.WithTimeout(context.Background(), 5*time.Second)
		defer detener()
		if _, err := admin.Exec(limpieza, "DROP SCHEMA "+esquema+" CASCADE"); err != nil {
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
	return pool
}

func TestPostgresMigracionesYMediosDeEjemplo(t *testing.T) {
	pool := baseDePrueba(t)
	ctx := context.Background()
	if err := Migrar(ctx, pool); err != nil {
		t.Fatal(err)
	}
	repo := Medios{Pool: pool}
	for _, caso := range []struct {
		id     string
		activo bool
		saldo  int64
		fallos int16
	}{
		{"mp-demo-1", true, 5000000, 0}, {"mp-inactivo", false, 5000000, 0},
		{"mp-sin-saldo", true, 0, 0}, {"mp-fallo-transitorio", true, 5000000, 2},
	} {
		medio, err := repo.Buscar(ctx, caso.id)
		if err != nil || medio.Activo != caso.activo || medio.SaldoCentavos != caso.saldo ||
			medio.FallosTransitorios != caso.fallos || medio.LimiteCentavos != 1000000 {
			t.Fatalf("medio %s = %+v, error=%v", caso.id, medio, err)
		}
	}
	if _, err := repo.Buscar(ctx, "mp-inexistente"); !errors.Is(err, pagos.ErrNoExiste) {
		t.Fatalf("medio inexistente: %v", err)
	}
	// Reiniciar no recarga ni restaura el saldo de los datos iniciales.
	if _, err := pool.Exec(ctx, "UPDATE medio_pago SET saldo_centavos = 123 WHERE id = 'mp-demo-1'"); err != nil {
		t.Fatal(err)
	}
	if err := Migrar(ctx, pool); err != nil {
		t.Fatal(err)
	}
	medio, err := repo.Buscar(ctx, "mp-demo-1")
	if err != nil || medio.SaldoCentavos != 123 {
		t.Fatalf("la migración repetida alteró el saldo: %+v %v", medio, err)
	}
	var cantidad int
	if err := pool.QueryRow(ctx, "SELECT count(*) FROM schema_migrations").Scan(&cantidad); err != nil || cantidad != len(migraciones) {
		t.Fatalf("historial: %d, %v", cantidad, err)
	}
	// SQL parametrizado: una cadena arbitraria no debe convertirse en una consulta.
	if _, err := repo.Buscar(ctx, "' OR true --"); !errors.Is(err, pagos.ErrNoExiste) {
		t.Fatal(err)
	}
}

func TestPostgresArranqueConcurrente(t *testing.T) {
	pool := baseDePrueba(t)
	ctx, cancelar := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancelar()
	errores := make(chan error, 2)
	var grupo sync.WaitGroup
	for range 2 {
		grupo.Go(func() { errores <- Migrar(ctx, pool) })
	}
	grupo.Wait()
	close(errores)
	for err := range errores {
		if err != nil {
			t.Fatal(err)
		}
	}
	var cantidad int
	if err := pool.QueryRow(ctx, "SELECT count(*) FROM medio_pago").Scan(&cantidad); err != nil || cantidad != 4 {
		t.Fatalf("medios duplicados: %d, %v", cantidad, err)
	}
}

func TestPostgresDetectaMigracionModificada(t *testing.T) {
	pool := baseDePrueba(t)
	ctx := context.Background()
	if err := Migrar(ctx, pool); err != nil {
		t.Fatal(err)
	}
	if _, err := pool.Exec(ctx, "UPDATE schema_migrations SET checksum = 'alterado' WHERE version = 1"); err != nil {
		t.Fatal(err)
	}
	if err := Migrar(ctx, pool); err == nil {
		t.Fatal("no debe aceptar cambios sobre una migración ya aplicada")
	}
}

func TestPostgresRestriccionesYMontosGrandes(t *testing.T) {
	pool := baseDePrueba(t)
	ctx := context.Background()
	if err := Migrar(ctx, pool); err != nil {
		t.Fatal(err)
	}
	for _, columna := range []string{"limite_centavos", "saldo_centavos", "fallos_transitorios"} {
		if _, err := pool.Exec(ctx, "UPDATE medio_pago SET "+columna+" = -1 WHERE id = 'mp-demo-1'"); err == nil {
			t.Fatalf("se aceptó %s negativo", columna)
		}
	}
	if _, err := pool.Exec(ctx, "UPDATE medio_pago SET limite_centavos = 5000000000, saldo_centavos = 6000000000 WHERE id = 'mp-demo-1'"); err != nil {
		t.Fatal(err)
	}
	medio, err := (Medios{Pool: pool}).Buscar(ctx, "mp-demo-1")
	if err != nil || medio.LimiteCentavos != 5000000000 || medio.SaldoCentavos != 6000000000 {
		t.Fatalf("monto truncado: %+v %v", medio, err)
	}
}
