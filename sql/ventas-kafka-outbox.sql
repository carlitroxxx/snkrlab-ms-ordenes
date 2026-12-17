CREATE TABLE IF NOT EXISTS venta_outbox (
    orden_id BIGINT NOT NULL,
    mensaje JSON NOT NULL,
    disponible_desde DATETIME(6) NOT NULL,
    PRIMARY KEY (orden_id),
    KEY idx_venta_outbox_disponible (disponible_desde, orden_id)
) ENGINE=InnoDB;
