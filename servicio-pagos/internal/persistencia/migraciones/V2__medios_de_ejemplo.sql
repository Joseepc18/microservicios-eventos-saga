-- Todo el dinero se guarda en centavos, sin coma flotante.
INSERT INTO medio_pago (id, activo, limite_centavos, saldo_centavos, fallos_transitorios) VALUES
    ('mp-demo-1',            true,  1000000, 5000000, 0),
    ('mp-inactivo',          false, 1000000, 5000000, 0),
    ('mp-sin-saldo',         true,  1000000,       0, 0),
    ('mp-fallo-transitorio', true,  1000000, 5000000, 2);
