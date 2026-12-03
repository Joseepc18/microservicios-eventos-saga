CREATE TABLE medio_pago (
    id                  VARCHAR(64) PRIMARY KEY,
    activo              BOOLEAN NOT NULL,
    limite_centavos     BIGINT NOT NULL CHECK (limite_centavos >= 0),
    saldo_centavos      BIGINT NOT NULL CHECK (saldo_centavos >= 0),
    -- Configuración del simulador de cobros de #7. Validar no consume estos fallos.
    fallos_transitorios SMALLINT NOT NULL DEFAULT 0 CHECK (fallos_transitorios >= 0),
    creado_en           TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now()
);
