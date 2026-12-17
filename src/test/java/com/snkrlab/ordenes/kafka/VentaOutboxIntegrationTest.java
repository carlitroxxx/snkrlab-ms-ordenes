package com.snkrlab.ordenes.kafka;

import com.snkrlab.ordenes.client.PagoClient;
import com.snkrlab.ordenes.dto.CrearOrdenDTO;
import com.snkrlab.ordenes.dto.PagoConsultaDTO;
import com.snkrlab.ordenes.model.DetalleOrden;
import com.snkrlab.ordenes.model.EstadoOrden;
import com.snkrlab.ordenes.model.Orden;
import com.snkrlab.ordenes.rabbitmq.RabbitMQConfig;
import com.snkrlab.ordenes.repository.OrdenRepository;
import com.snkrlab.ordenes.service.ComprobanteService;
import com.snkrlab.ordenes.service.ConfirmacionOrdenService;
import com.snkrlab.ordenes.service.OrdenService;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@EnabledIfEnvironmentVariable(named = "VENTAS_KAFKA_IT", matches = "true")
@SpringBootTest(properties = "snkrlab.kafka.ventas-poll-ms=3600000")
class VentaOutboxIntegrationTest {
    private static final String USUARIO = "ventas-kafka-it";

    @Autowired OrdenService ordenes;
    @Autowired ConfirmacionOrdenService confirmaciones;
    @Autowired OrdenRepository repository;
    @Autowired ComprobanteService comprobantes;
    @Autowired VentaOutboxPublisher publisher;
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired PlatformTransactionManager tx;
    @Autowired RabbitTemplate rabbit;
    @Value("${spring.kafka.bootstrap-servers}") String bootstrap;
    @Value("${snkrlab.kafka.ventas-topic}") String topico;
    @MockitoBean PagoClient pago;

    @Test
    void confirmacionPersistidaPublicaUnaVentaYElComprobanteSigueEnRabbit() throws Exception {
        Orden compra = pendiente();
        long pagoId = compra.getId();
        Jwt usuario = jwt();
        when(pago.consultar(pagoId, usuario)).thenReturn(pago(compra, "APROBADO"));
        assertEquals(EstadoOrden.CONFIRMADA, confirmaciones.confirmar(compra.getId(), pagoId, usuario).getEstado());
        confirmaciones.confirmar(compra.getId(), pagoId, usuario);
        assertEquals(1, filasOutbox(compra.getId()));

        try (var pool = Executors.newFixedThreadPool(2)) {
            var uno = pool.submit(publisher::publicarSiguiente);
            var dos = pool.submit(publisher::publicarSiguiente);
            assertNotEquals(uno.get(15, TimeUnit.SECONDS), dos.get(15, TimeUnit.SECONDS));
        }
        assertEquals(0, filasOutbox(compra.getId()));
        try (var reader = new KafkaConsumer<>(Map.of(
                "bootstrap.servers", bootstrap,
                "group.id", "ordenes-ventas-it-" + UUID.randomUUID(),
                "auto.offset.reset", "earliest",
                "enable.auto.commit", false), new StringDeserializer(), new StringDeserializer())) {
            reader.subscribe(List.of(topico));
            VentaRegistradaMensaje venta = null;
            long fin = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            while (venta == null && System.nanoTime() < fin) {
                for (var registro : reader.poll(Duration.ofMillis(500))) {
                    if (compra.getId().toString().equals(registro.key())) {
                        venta = json.readValue(registro.value(), VentaRegistradaMensaje.class);
                    }
                }
            }
            assertNotNull(venta);
            assertEquals(4500, venta.getTotal());
            assertEquals(3, venta.getItems().getFirst().getCantidad());
        }

        comprobantes.enviarComprobante(compra.getId(), USUARIO, "prueba@example.test");
        assertNotNull(rabbit.receive(RabbitMQConfig.COLA_CORREOS, 5000));
        assertNull(new RabbitAdmin(rabbit).getQueueInfo("reportes.ventas.queue"));
    }

    @Test
    void anulacionYRollbackNoProducenVentas() {
        Orden compra = pendiente();
        Jwt usuario = jwt();
        long pagoId = compra.getId();
        when(pago.consultar(pagoId, usuario)).thenReturn(pago(compra, "ANULADO"));
        confirmaciones.cerrarSinCompra(compra.getId(), compra.getCheckoutId(), pagoId, usuario);
        assertEquals(EstadoOrden.ANULADA, repository.findById(compra.getId()).orElseThrow().getEstado());
        assertEquals(0, filasOutbox(compra.getId()));

        Long id = new TransactionTemplate(tx).execute(status -> {
            Orden registrada = ordenes.registrar(USUARIO, List.of(producto()));
            status.setRollbackOnly();
            return registrada.getId();
        });
        assertEquals(0, filasOutbox(id));
        assertFalse(repository.existsById(id));
    }

    @Test
    void conservaVentaSiKafkaNoConfirmaYDespachaAlRecuperarse() {
        Orden compra = ordenes.registrar(USUARIO, List.of(producto()));
        var falla = new VentaOutboxPublisher(jdbc, kafka, topico + "-ausente");
        assertEquals(Boolean.TRUE, new TransactionTemplate(tx).execute(status -> falla.publicarSiguiente()));
        assertEquals(1, filasOutbox(compra.getId()));
        assertFalse(publisher.publicarSiguiente());

        jdbc.update("UPDATE venta_outbox SET disponible_desde = UTC_TIMESTAMP(6) WHERE orden_id = ?", compra.getId());
        assertTrue(publisher.publicarSiguiente());
        assertEquals(0, filasOutbox(compra.getId()));
    }

    private static Jwt jwt() {
        return Jwt.withTokenValue("prueba").header("alg", "RS256").claim("oid", USUARIO).build();
    }

    private Orden pendiente() {
        var dto = new CrearOrdenDTO();
        dto.setCheckoutId(UUID.randomUUID());
        dto.setItems(List.of(producto()));
        return ordenes.registrarPendiente(USUARIO, dto);
    }

    private static DetalleOrden producto() {
        var item = new DetalleOrden();
        item.setProductoId(99L);
        item.setNombreProducto("Producto de integración Kafka");
        item.setCantidad(3);
        item.setPrecioUnitario(1500);
        return item;
    }

    private static PagoConsultaDTO pago(Orden compra, String resultado) {
        return new PagoConsultaDTO(compra.getId(), compra.getId(), USUARIO, compra.getTotal(), "CLP", resultado);
    }

    private int filasOutbox(Long id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM venta_outbox WHERE orden_id = ?", Integer.class, id);
    }
}
