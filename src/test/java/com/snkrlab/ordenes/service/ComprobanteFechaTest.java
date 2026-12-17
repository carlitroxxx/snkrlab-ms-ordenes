package com.snkrlab.ordenes.service;

import com.snkrlab.ordenes.model.EstadoOrden;
import com.snkrlab.ordenes.model.Orden;
import com.snkrlab.ordenes.rabbitmq.CorreoMensaje;
import com.snkrlab.ordenes.rabbitmq.RabbitMQConfig;
import java.time.LocalDateTime;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class ComprobanteFechaTest {
    @ParameterizedTest
    @CsvSource({
        "2026-12-17T03:38:01.298405,17/12/2026 00:38",
        "2026-07-15T03:38:01,14/07/2026 23:38"
    })
    void muestraHoraChilenaEnElComprobante(String fechaUtc, String fechaVisible) {
        var orden = new Orden();
        orden.setId(93L);
        orden.setEstado(EstadoOrden.CONFIRMADA);
        orden.setTotal(4500);
        orden.setFecha(LocalDateTime.parse(fechaUtc));
        var ordenes = mock(OrdenService.class);
        when(ordenes.obtenerPorId(93L, "cliente")).thenReturn(orden);
        var rabbit = mock(RabbitTemplate.class);

        new ComprobanteService(ordenes, rabbit).enviarComprobante(93L, "cliente", "prueba@example.test");

        var correos = ArgumentCaptor.forClass(CorreoMensaje.class);
        verify(rabbit).convertAndSend(eq(""), eq(RabbitMQConfig.COLA_CORREOS), correos.capture());
        assertTrue(correos.getValue().getBody().contains("Fecha: " + fechaVisible));
    }
}
