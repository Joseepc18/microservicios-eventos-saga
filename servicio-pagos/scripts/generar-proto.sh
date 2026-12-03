#!/usr/bin/env sh
# Ejecutar desde servicio-pagos/. Versiones de los plugins fijadas en Dockerfile.
set -eu
MODULE=github.com/Joseepc18/microservicios-eventos-saga/servicio-pagos
protoc -I ../proto \
  --go_out=. --go_opt="module=$MODULE" \
  --go-grpc_out=. --go-grpc_opt="module=$MODULE" \
  ../proto/pagos/v1/pagos.proto
