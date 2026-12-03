package persistencia

import (
	"context"
	"crypto/sha256"
	"embed"
	"errors"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

//go:embed migraciones/*.sql
var archivos embed.FS

var migraciones = []string{"V1__crear_medio_pago.sql", "V2__medios_de_ejemplo.sql", "V3__cobros_y_mensajeria.sql"}

// Migrar aplica el esquema y los datos una sola vez, incluso con arranques simultáneos.
// Las migraciones viven en el binario: funcionan también sobre un volumen ya existente.
func Migrar(ctx context.Context, pool *pgxpool.Pool) error {
	tx, err := pool.Begin(ctx)
	if err != nil {
		return fmt.Errorf("abrir migración: %w", err)
	}
	defer func() {
		limpieza, cancelar := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancelar()
		_ = tx.Rollback(limpieza)
	}()
	if _, err = tx.Exec(ctx, `SELECT pg_advisory_xact_lock(6062026)`); err != nil {
		return fmt.Errorf("bloquear migraciones: %w", err)
	}
	if _, err = tx.Exec(ctx, `CREATE TABLE IF NOT EXISTS schema_migrations (
		version INTEGER PRIMARY KEY, nombre TEXT NOT NULL, checksum TEXT NOT NULL,
		aplicada_en TIMESTAMPTZ NOT NULL DEFAULT now())`); err != nil {
		return fmt.Errorf("crear historial de migraciones: %w", err)
	}
	for indice, nombre := range migraciones {
		contenido, err := archivos.ReadFile("migraciones/" + nombre)
		if err != nil {
			return err
		}
		checksum := fmt.Sprintf("%x", sha256.Sum256(contenido))
		var registrado string
		err = tx.QueryRow(ctx, `SELECT checksum FROM schema_migrations WHERE version = $1`, indice+1).Scan(&registrado)
		switch {
		case err == nil:
			if registrado != checksum {
				return fmt.Errorf("la migración aplicada %s fue modificada", nombre)
			}
			continue
		case !errors.Is(err, pgx.ErrNoRows):
			return fmt.Errorf("consultar migración %s: %w", nombre, err)
		}
		if _, err = tx.Exec(ctx, string(contenido)); err != nil {
			return fmt.Errorf("aplicar %s: %w", nombre, err)
		}
		if _, err = tx.Exec(ctx, `INSERT INTO schema_migrations (version, nombre, checksum) VALUES ($1, $2, $3)`,
			indice+1, nombre, checksum); err != nil {
			return fmt.Errorf("registrar %s: %w", nombre, err)
		}
	}
	return tx.Commit(ctx)
}
