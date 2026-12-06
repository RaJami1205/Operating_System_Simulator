/*
 * Modela los bits de asignación global, incluidos metadata reservada y padding. Permite preparar
 * lotes de asignación o liberación.
 */
package io.github.rajami1205.filesystem.model.disk;

import java.util.Arrays;
import java.util.BitSet;
import java.util.ArrayList;
import java.util.List;

/** Bitmap persistente inmutable con padding no disponible. BitSet utiliza el orden LSB-first de D01. */
public final class AllocationBitmap {
    private final DiskGeometry geometry;
    private final byte[] bytes;

    /**
     * Asocia los bits de asignación a la geometría.
     *
     * @param geometry geometría validada del disco
     * @param bytes bytes de la representación binaria
     */
    private AllocationBitmap(DiskGeometry geometry, byte[] bytes) {
        this.geometry = geometry;
        this.bytes = bytes;
    }

    /**
     * Inicializa metadata reservada y padding como ocupados.
     *
     * @param geometry geometría validada del disco
     * @return mapa de asignación
     */
    public static AllocationBitmap initial(DiskGeometry geometry) {
        int length = Math.toIntExact(geometry.bitmapRegionBytes());
        BitSet bits = new BitSet(length * 8);
        bits.set(0, geometry.firstAllocatable());
        bits.set(geometry.totalBlocks(), length * 8);
        return new AllocationBitmap(geometry, Arrays.copyOf(bits.toByteArray(), length));
    }

    /**
     * Valida y carga la representación física del bitmap.
     *
     * @param geometry geometría validada del disco
     * @param source origen de la operación
     * @return mapa de asignación
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public static AllocationBitmap decode(DiskGeometry geometry, byte[] source) {
        if (source.length != geometry.bitmapRegionBytes())
            throw new IllegalArgumentException("Invalid bitmap length");
        byte[] bytes = source.clone();
        BitSet bits = BitSet.valueOf(bytes);
        if (bits.nextClearBit(0) < geometry.firstAllocatable()
                || bits.nextClearBit(geometry.totalBlocks()) < bytes.length * 8)
            throw new IllegalArgumentException("Free bit in reserved or unavailable space");
        return new AllocationBitmap(geometry, bytes);
    }

    /**
     * Consulta el bit correspondiente al bloque global.
     *
     * @param block bloque que se consulta
     * @return true si el bit marca el bloque como ocupado
     */
    public boolean occupied(int block) {
        geometry.offset(block);
        return (bytes[block / 8] & (1 << (block % 8))) != 0;
    }

    /**
     * Obtiene los bytes de la Allocation Bitmap.
     *
     * @return copia de los bytes de la Allocation Bitmap
     */
    public byte[] bytes() { return bytes.clone(); }

    /**
     * Copia la página solicitada del bitmap. Copia directamente una página codificada en el bloque
     * físico preparado.
     *
     * @param page página solicitada
     * @param target destino solicitado
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public void copyPage(int page, byte[] target) {
        if (target.length != geometry.blockSize() || page < 0 || page >= geometry.bitmapBlocks())
            throw new IllegalArgumentException("Invalid bitmap page");
        System.arraycopy(bytes, page * target.length, target, 0, target.length);
    }

    public record Reservation(AllocationBitmap bitmap, List<Integer> blocks) {}

    /**
     * Reserva el lote completo de bloques libres en orden ascendente.
     *
     * @param count cantidad solicitada
     * @return reserva con el bitmap y los bloques asignados
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     * @throws CapacityExceeded si la capacidad disponible resulta insuficiente
     */
    public Reservation allocate(int count) {
        if (count < 0) throw new IllegalArgumentException("Invalid allocation size");
        // Una solicitud superior al área dinámica constituye falta de capacidad.
        if (count > geometry.allocatableBlocks()) throw new CapacityExceeded("Allocation exceeds the disk");
        if (count == 0) return new Reservation(this, List.of());
        List<Integer> selected = new ArrayList<>();
        byte[] candidate = bytes.clone();
        for (int id = geometry.firstAllocatable(); id < geometry.totalBlocks(); id++) {
            if (occupied(id)) continue;
            selected.add(id);
            candidate[id / 8] |= (byte) (1 << (id % 8));
            if (selected.size() == count)
                return new Reservation(new AllocationBitmap(geometry, candidate), List.copyOf(selected));
        }
        throw new CapacityExceeded("Insufficient free blocks");
    }

    /**
     * Libera el lote tras validar todos sus identificadores.
     *
     * @param ids identificadores que intervienen
     * @return mapa de asignación
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public AllocationBitmap release(List<Integer> ids) {
        if (ids.isEmpty()) return this;
        BitSet releasing = new BitSet();
        for (int id : ids) {
            if (id < geometry.firstAllocatable() || !occupied(id) || releasing.get(id))
                throw new IllegalArgumentException("Invalid block release: " + id);
            releasing.set(id);
        }
        byte[] candidate = bytes.clone();
        for (int id : ids) candidate[id / 8] &= (byte) ~(1 << (id % 8));
        return new AllocationBitmap(geometry, candidate);
    }
}
