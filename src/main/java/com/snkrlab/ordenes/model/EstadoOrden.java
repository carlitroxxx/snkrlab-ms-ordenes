package com.snkrlab.ordenes.model;

public final class EstadoOrden {
    public static final String REGISTRADA = "REGISTRADA";
    public static final String PENDIENTE_PAGO = "PENDIENTE_PAGO";
    public static final String CONFIRMADA = "CONFIRMADA";
    public static final String ANULADA = "ANULADA";
    public static final String RECHAZADA_PAGO = "RECHAZADA_PAGO";

    public static boolean compraExitosa(Orden orden) {
        String estado = orden.getEstado();
        if (PENDIENTE_PAGO.equals(estado) || ANULADA.equals(estado) || RECHAZADA_PAGO.equals(estado))
            return false;
        return REGISTRADA.equals(estado) || CONFIRMADA.equals(estado) || orden.getPagoId() != null;
    }
    private EstadoOrden() {}
}
