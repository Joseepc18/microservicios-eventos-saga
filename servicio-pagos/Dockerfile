# Contexto de construcción: raíz del repositorio.
FROM golang:1.27-bookworm AS herramientas
RUN apt-get update && apt-get install -y --no-install-recommends protobuf-compiler \
    && rm -rf /var/lib/apt/lists/*
RUN go install google.golang.org/protobuf/cmd/protoc-gen-go@v1.36.12 \
    && go install google.golang.org/grpc/cmd/protoc-gen-go-grpc@v1.6.2

FROM herramientas AS generacion
WORKDIR /workspace/servicio-pagos
COPY proto/ /workspace/proto/
COPY servicio-pagos/scripts/ scripts/
RUN sh scripts/generar-proto.sh

FROM generacion AS fuentes
COPY servicio-pagos/go.mod servicio-pagos/go.sum ./
RUN go mod download
COPY servicio-pagos/ ./
# Se regenera siempre: el contrato es la fuente de verdad, también en Docker.
RUN sh scripts/generar-proto.sh

FROM fuentes AS pruebas
CMD ["go", "test", "-race", "./..."]

FROM fuentes AS compilacion
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/servidor ./cmd/servidor

FROM debian:bookworm-slim AS ejecucion
RUN useradd --system --uid 10001 --no-create-home appuser
WORKDIR /app
COPY --from=compilacion /out/servidor /app/servidor
USER appuser
EXPOSE 9090
ENTRYPOINT ["/app/servidor"]
