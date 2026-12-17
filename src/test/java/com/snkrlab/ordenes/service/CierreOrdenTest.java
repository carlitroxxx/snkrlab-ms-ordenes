package com.snkrlab.ordenes.service;

import com.snkrlab.ordenes.client.PagoClient;
import com.snkrlab.ordenes.dto.PagoConsultaDTO;
import com.snkrlab.ordenes.model.*;
import com.snkrlab.ordenes.repository.OrdenRepository;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CierreOrdenTest {
    private final OrdenRepository repo = mock(OrdenRepository.class);
    private final PagoClient remoto = mock(PagoClient.class);
    private final EntityManager em = mock(EntityManager.class);
    private final ApplicationEventPublisher eventos = mock(ApplicationEventPublisher.class);
    private final PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
    private final ConfirmacionOrdenService servicio = new ConfirmacionOrdenService(
            repo, new PagoValidacionService(remoto,"issuer"),em,tx,"issuer");
    private final Jwt cliente = Jwt.withTokenValue("prueba").header("alg","RS256").subject("cliente")
            .claim("iss","issuer").build();

    CierreOrdenTest() {
        when(tx.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        servicio.setApplicationEventPublisher(eventos);
    }

    @Test void anulaORechazaUnaVezYSinPublicarVenta() {
        for (var resultado : List.of("ANULADO","RECHAZADO")) {
            Orden orden = preparar(EstadoOrden.PENDIENTE_PAGO);
            when(remoto.consultar(10L,cliente)).thenReturn(pago(resultado,1L));
            servicio.cerrarSinCompra(1L,orden.getCheckoutId(),10L,cliente);
            servicio.cerrarSinCompra(1L,orden.getCheckoutId(),10L,cliente);
            assertEquals(resultado.equals("ANULADO") ? EstadoOrden.ANULADA : EstadoOrden.RECHAZADA_PAGO,
                    orden.getEstado());
            assertEquals(10L,orden.getPagoId());
            verify(repo).saveAndFlush(orden);
            clearInvocations(repo);
        }
        verifyNoInteractions(eventos);
    }

    @Test void inciertoAprobadoOAjenoNoCierranOrdenPendiente() {
        Orden orden = preparar(EstadoOrden.PENDIENTE_PAGO);
        for (var resultado : List.of("INCIERTO","APROBADO")) {
            when(remoto.consultar(10L,cliente)).thenReturn(pago(resultado,1L));
            assertThrows(ResponseStatusException.class,
                    () -> servicio.cerrarSinCompra(1L,orden.getCheckoutId(),10L,cliente));
        }
        when(remoto.consultar(10L,cliente)).thenReturn(pago("ANULADO",2L));
        assertThrows(ResponseStatusException.class,
                () -> servicio.cerrarSinCompra(1L,orden.getCheckoutId(),10L,cliente));
        assertEquals(EstadoOrden.PENDIENTE_PAGO,orden.getEstado());
        assertNull(orden.getPagoId());
        verify(repo,never()).saveAndFlush(any());
    }

    @Test void confirmacionConcurrenteImpideCierreNegativo() {
        Orden orden = preparar(EstadoOrden.PENDIENTE_PAGO);
        Orden confirmada = orden(EstadoOrden.CONFIRMADA);
        confirmada.setCheckoutId(orden.getCheckoutId());
        confirmada.setPagoId(20L);
        when(repo.bloquearPorIdYUsuario(1L,"cognito:cliente")).thenReturn(Optional.of(confirmada));
        when(remoto.consultar(10L,cliente)).thenReturn(pago("ANULADO",1L));
        assertThrows(ResponseStatusException.class,
                () -> servicio.cerrarSinCompra(1L,orden.getCheckoutId(),10L,cliente));
        assertEquals(20L,confirmada.getPagoId());
        assertEquals(EstadoOrden.CONFIRMADA,confirmada.getEstado());
        verify(repo,never()).saveAndFlush(any());
        verifyNoInteractions(eventos);
    }

    @Test void historialExcluyePendientesYTerminalesNegativasYConservaComprasLegitimas() {
        var pendiente = orden(EstadoOrden.PENDIENTE_PAGO);
        var anulada = orden(EstadoOrden.ANULADA);
        anulada.setPagoId(10L);
        var rechazada = orden(EstadoOrden.RECHAZADA_PAGO);
        rechazada.setPagoId(11L);
        var confirmada = orden(EstadoOrden.CONFIRMADA);
        var posterior = orden("ENTREGADA");
        posterior.setPagoId(20L);
        var historica = orden(EstadoOrden.REGISTRADA);
        when(repo.findByUsuarioIdOrderByFechaDesc("cognito:cliente")).thenReturn(
                List.of(pendiente,anulada,rechazada,confirmada,posterior,historica));
        assertEquals(List.of(confirmada,posterior,historica),
                new OrdenService(repo,eventos,tx).obtenerPorUsuario("cognito:cliente"));
    }

    private Orden preparar(String estado) {
        var orden = orden(estado);
        when(repo.findByIdAndUsuarioId(1L,"cognito:cliente")).thenReturn(Optional.of(orden));
        when(repo.bloquearPorIdYUsuario(1L,"cognito:cliente")).thenReturn(Optional.of(orden));
        return orden;
    }

    private Orden orden(String estado) {
        var orden = new Orden();
        orden.setId(1L);
        orden.setUsuarioId("cognito:cliente");
        orden.setCheckoutId(UUID.randomUUID());
        orden.setEstado(estado);
        orden.setTotal(1000);
        orden.setMoneda("CLP");
        return orden;
    }

    private PagoConsultaDTO pago(String estado, Long ordenId) {
        return new PagoConsultaDTO(10L,ordenId,"cognito:cliente",1000,"CLP",estado);
    }
}
