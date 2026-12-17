package com.snkrlab.ordenes.kafka;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.json.JsonMapper;

@Component
class VentaOutbox {
    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    VentaOutbox(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void registrar(VentaRegistradaMensaje venta) {
        jdbc.update("""
                INSERT INTO venta_outbox (orden_id, mensaje, disponible_desde)
                VALUES (?, ?, UTC_TIMESTAMP(6))
                """, venta.getOrdenId(), json.writeValueAsString(venta));
    }
}
