package eventos

import (
	"encoding/json"
	"errors"
	"math"
	"strings"
	"testing"

	"github.com/google/uuid"
)

func TestContratoDeCobro(t *testing.T) {
	_, cuerpo, err := Nuevo(ProcesarPago, uuid.NewString(), map[string]any{
		"pedidoId": int64(1), "medioPagoId": "mp-demo-1", "montoCentavos": int64(math.MaxInt64),
	})
	if err != nil {
		t.Fatal(err)
	}
	comando, err := Decodificar(cuerpo)
	if err != nil || comando.MontoCentavos != math.MaxInt64 || comando.PedidoID != 1 {
		t.Fatalf("%+v %v", comando, err)
	}
	var raiz map[string]any
	if err := json.Unmarshal(cuerpo, &raiz); err != nil {
		t.Fatal(err)
	}
	for _, campo := range []string{"eventId", "tipo", "fecha", "correlationId", "datos"} {
		copia := map[string]any{}
		for k, v := range raiz {
			copia[k] = v
		}
		delete(copia, campo)
		invalido, _ := json.Marshal(copia)
		if _, err := Decodificar(invalido); !errors.Is(err, ErrNoProcesable) {
			t.Errorf("se aceptó ausencia de %s", campo)
		}
	}
}

func TestMensajesNoProcesables(t *testing.T) {
	_, cuerpo, _ := Nuevo(ProcesarPago, uuid.NewString(), map[string]any{"pedidoId": 1, "medioPagoId": "mp", "montoCentavos": 1})
	for _, texto := range []string{
		`null`, `[]`, `{`, string(cuerpo) + ` {}`,
		strings.Replace(string(cuerpo), ProcesarPago, "pago.comando.desconocido", 1),
		strings.Replace(string(cuerpo), `"pedidoId":1`, `"pedidoId":"1"`, 1),
		strings.Replace(string(cuerpo), `"pedidoId":1`, `"pedidoId":1.0`, 1),
		strings.Replace(string(cuerpo), `"pedidoId":1`, `"pedidoId":0`, 1),
		strings.Replace(string(cuerpo), `"montoCentavos":1`, `"montoCentavos":null`, 1),
		strings.Replace(string(cuerpo), `"montoCentavos":1`, `"montoCentavos":-1`, 1),
		strings.Replace(string(cuerpo), `"montoCentavos":1`, `"montoCentavos":9223372036854775808`, 1),
		strings.Replace(string(cuerpo), `"medioPagoId":"mp"`, `"medioPagoId":null`, 1),
		strings.Replace(string(cuerpo), `"medioPagoId":"mp"`, `"medioPagoId":" "`, 1),
	} {
		if _, err := Decodificar([]byte(texto)); !errors.Is(err, ErrNoProcesable) {
			t.Errorf("se aceptó %s: %v", texto, err)
		}
	}
}
