/*
 * Expresa el rechazo de una operación válida que excede una capacidad de almacenamiento o el
 * presupuesto de transacción.
 */
package io.github.rajami1205.filesystem.model.disk;

/** Una solicitud válida excede los bloques libres, una tabla fija o el presupuesto de staging. */
public final class CapacityExceeded extends IllegalArgumentException {
    /**
     * Comunica que la capacidad disponible impide completar la operación.
     *
     * @param message detalle del fallo
     */
    public CapacityExceeded(String message) {
        super(message);
    }
}
