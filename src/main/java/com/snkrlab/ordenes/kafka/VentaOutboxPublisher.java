package com.snkrlab.ordenes.kafka;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Component
class VentaOutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(VentaOutboxPublisher.class);

    private final JdbcTemplate jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final String topico;

    VentaOutboxPublisher(JdbcTemplate jdbc, KafkaTemplate<String, String> kafka,
                        @Value("${snkrlab.kafka.ventas-topic}") String topico) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.topico = topico;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean publicarSiguiente() {
        var pendientes = jdbc.query("""
                SELECT orden_id, mensaje FROM venta_outbox
                WHERE disponible_desde <= UTC_TIMESTAMP(6)
                ORDER BY disponible_desde, orden_id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (rs, row) -> new Pendiente(rs.getLong("orden_id"), rs.getString("mensaje")));
        if (pendientes.isEmpty()) {
            return false;
        }

        Pendiente venta = pendientes.getFirst();
        try {
            kafka.send(topico, Long.toString(venta.ordenId()), venta.mensaje())
                    .get(9, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Publicacion de venta interrumpida", ex);
        } catch (ExecutionException | TimeoutException | RuntimeException ex) {
            jdbc.update("""
                    UPDATE venta_outbox
                    SET disponible_desde = UTC_TIMESTAMP(6) + INTERVAL 30 SECOND
                    WHERE orden_id = ?
                    """, venta.ordenId());
            log.warn("Venta {} pendiente de publicacion Kafka ({})", venta.ordenId(),
                    ex.getClass().getSimpleName());
            return true;
        }

        jdbc.update("DELETE FROM venta_outbox WHERE orden_id = ?", venta.ordenId());
        return true;
    }

    private record Pendiente(long ordenId, String mensaje) {}

    @Component
    @EnableScheduling
    static class Despachador {
        private final VentaOutboxPublisher publisher;

        Despachador(VentaOutboxPublisher publisher) {
            this.publisher = publisher;
        }

        @Scheduled(fixedDelayString = "${snkrlab.kafka.ventas-poll-ms:1000}",
                initialDelayString = "${snkrlab.kafka.ventas-poll-ms:1000}")
        void despachar() {
            for (int i = 0; i < 20; i++) {
                if (!publisher.publicarSiguiente()) {
                    return;
                }
            }
        }
    }
}
