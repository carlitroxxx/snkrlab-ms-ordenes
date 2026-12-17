package com.snkrlab.ordenes.service;

import com.snkrlab.ordenes.model.*;
import com.snkrlab.ordenes.repository.OrdenRepository;
import com.snkrlab.ordenes.kafka.VentaRegistradaMensaje;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.ApplicationEventPublisherAware;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ConfirmacionOrdenService implements ApplicationEventPublisherAware {
    private ApplicationEventPublisher eventPublisher;

    @Override
    public void setApplicationEventPublisher(ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }
    private final OrdenRepository repository;
    private final PagoValidacionService pagos;
    private final EntityManager entityManager;
    private final TransactionTemplate transaccion;
    private final String cognitoIssuer;

    public ConfirmacionOrdenService(OrdenRepository repository, PagoValidacionService pagos,
            EntityManager entityManager, PlatformTransactionManager manager,
            @Value("${app.seguridad.cognito-issuer}") String cognitoIssuer) {
        this.repository = repository; this.pagos = pagos; this.entityManager = entityManager;
        this.cognitoIssuer = cognitoIssuer;
        transaccion = new TransactionTemplate(manager);
        transaccion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Orden confirmar(Long id, Long pagoId, Jwt jwt) {
        if (pagoId == null || pagoId <= 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        String usuario = usuario(jwt);
        Orden inicial = repository.findByIdAndUsuarioId(id, usuario)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (yaConfirmada(inicial, pagoId)) return inicial;
        var pago = pagos.validar(inicial, pagoId, jwt);
        try {
            return transaccion.execute(status -> {
                Orden orden = bloquear(id, usuario);
                if (yaConfirmada(orden, pagoId)) return orden;
                pagos.validarDatos(orden, pagoId, usuario, pago);
                orden.setPagoId(pagoId);
                orden.setEstado(EstadoOrden.CONFIRMADA);
                Orden guardada = repository.saveAndFlush(orden);
                eventPublisher.publishEvent(VentaRegistradaMensaje.desde(guardada));
                return guardada;
            });
        } catch (DataIntegrityViolationException | TransientDataAccessException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Conflicto al confirmar la orden. Reintente con el mismo pago.");
        }
    }

    private String usuario(Jwt jwt) {
        if (jwt == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        boolean cognito = cognitoIssuer.equals(jwt.getClaimAsString("iss"));
        String sujeto = cognito ? jwt.getSubject() : jwt.getClaimAsString("oid");
        if (sujeto == null || sujeto.isBlank()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return cognito ? "cognito:" + sujeto : sujeto;
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void cerrarSinCompra(Long id, UUID checkoutId, Long pagoId, Jwt jwt) {
        if (checkoutId == null || pagoId == null || pagoId <= 0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        String usuario = usuario(jwt);
        Orden inicial = repository.findByIdAndUsuarioId(id, usuario)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        verificarCierre(inicial, checkoutId, pagoId);
        var pago = pagos.consultarPropio(inicial, pagoId, jwt);
        if (pago == null) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Pago sin respuesta.");
        String destino = switch (pago.resultado()) {
            case "ANULADO" -> EstadoOrden.ANULADA;
            case "RECHAZADO" -> EstadoOrden.RECHAZADA_PAGO;
            default -> throw new ResponseStatusException(HttpStatus.CONFLICT, "El pago no tiene un cierre sin compra.");
        };
        try {
            transaccion.executeWithoutResult(status -> {
                Orden orden = bloquear(id, usuario);
                verificarCierre(orden, checkoutId, pagoId);
                pagos.validarCoincidencia(orden, pagoId, usuario, pago);
                if (destino.equals(orden.getEstado()) && pagoId.equals(orden.getPagoId())) return;
                if (!EstadoOrden.PENDIENTE_PAGO.equals(orden.getEstado())) throw conflictoCierre();
                orden.setPagoId(pagoId);
                orden.setEstado(destino);
                repository.saveAndFlush(orden);
            });
        } catch (DataIntegrityViolationException | TransientDataAccessException ex) {
            throw conflictoCierre();
        }
    }

    private Orden bloquear(Long id, String usuario) {
        Orden orden = repository.bloquearPorIdYUsuario(id, usuario)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        entityManager.refresh(orden, LockModeType.PESSIMISTIC_WRITE);
        if (!usuario.equals(orden.getUsuarioId())) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return orden;
    }

    private void verificarCierre(Orden orden, UUID checkoutId, Long pagoId) {
        if (!checkoutId.equals(orden.getCheckoutId())) throw conflictoCierre();
        String estado = orden.getEstado();
        if (EstadoOrden.PENDIENTE_PAGO.equals(estado) && orden.getPagoId() == null) return;
        if ((EstadoOrden.ANULADA.equals(estado) || EstadoOrden.RECHAZADA_PAGO.equals(estado))
                && pagoId.equals(orden.getPagoId())) return;
        throw conflictoCierre();
    }

    private ResponseStatusException conflictoCierre() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "La orden no permite este cierre de pago.");
    }

    private boolean yaConfirmada(Orden orden, Long pagoId) {
        if (EstadoOrden.CONFIRMADA.equals(orden.getEstado()) && pagoId.equals(orden.getPagoId())) return true;
        if (!EstadoOrden.PENDIENTE_PAGO.equals(orden.getEstado()) || orden.getPagoId() != null)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "La orden no permite esta confirmacion.");
        return false;
    }
}
