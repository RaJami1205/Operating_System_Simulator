/*
 * Traduce slots y cadenas de índices a bloques físicos. Recorre el layout para leer rangos y
 * verificar propiedad y asignación.
 */
package io.github.rajami1205.filesystem.infrastructure.disk;

import io.github.rajami1205.filesystem.model.disk.*;
import java.io.IOException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/** Direccionamiento físico y recorrido de sólo lectura sobre el canal propietario. */
public final class IndexedLayout {
    @FunctionalInterface
    public interface BlockReader {
        /**
         * Lee un bloque mediante el acceso suministrado.
         *
         * @param block bloque que se consulta
         * @return bytes del tramo solicitado
         * @throws IOException si falla la operación de entrada o salida
         */
        byte[] read(int block) throws IOException; }
    private final BlockReader reader;
    private final DiskGeometry g;

    /**
     * Utiliza el Virtual Disk como lector de bloques.
     *
     * @param disk imagen del Virtual Disk
     */
    public IndexedLayout(VirtualDisk disk) {
        this(disk.geometry(), disk::readBlock);
    }

    /**
     * Configura el recorrido sobre la geometría y el lector suministrados.
     *
     * @param geometry geometría validada del disco
     * @param reader reader del intercambio privado
     */
    public IndexedLayout(DiskGeometry geometry, BlockReader reader) {
        g = geometry;
        this.reader = reader;
    }

    /**
     * Calcula la posición absoluta del slot FCB.
     *
     * @param slot posición del registro en la tabla
     * @return la posición absoluta del slot FCB
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    private long slotOffset(int slot) {
        if (slot < 0 || slot >= g.fcbCapacity()) throw new IllegalArgumentException("Invalid slot");
        return (long) slot * DiskGeometry.FCB_BYTES;
    }

    /**
     * Localiza el bloque de la tabla que contiene el slot.
     *
     * @param slot posición del registro en la tabla
     * @return el bloque de la tabla que contiene el slot
     */
    public int tableBlock(int slot) { return g.fcbStart() + Math.toIntExact(slotOffset(slot) / g.blockSize()); }
    /**
     * Calcula la posición del registro dentro del bloque.
     *
     * @param slot posición del registro en la tabla
     * @return la posición del registro dentro del bloque
     */
    public int position(int slot) { return (int) (slotOffset(slot) % g.blockSize()); }

    /**
     * Lee el FCB y exige que esté activo.
     *
     * @param slot posición del registro en la tabla
     * @return FCB del recurso
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public Fcb active(int slot) throws IOException {
        Fcb record = StorageCodec.readFcb(reader.read(tableBlock(slot)), position(slot), g, slot);
        if (record == null) throw new IllegalArgumentException("Free FCB slot");
        return record;
    }

    @FunctionalInterface
    private interface SlotVisitor {
        /**
         * Visita el registro encontrado al recorrer la tabla.
         *
         * @param slot posición del registro en la tabla
         * @param record registro FCB
         * @return indica si se ha encontrado el slot buscado
         * @throws IOException si falla la operación de entrada o salida
         */
        boolean visit(int slot, Fcb record) throws IOException; }

    /**
     * Recorre los slots de la tabla FCB.
     *
     * @param visitor función que visita cada registro
     * @return slot seleccionado durante el recorrido
     * @throws IOException si falla la operación de entrada o salida
     */
    private int scan(SlotVisitor visitor) throws IOException {
        byte[] block = null;
        for (int slot = 0; slot < g.fcbCapacity(); slot++) {
            int offset = position(slot);
            if (offset == 0) block = reader.read(tableBlock(slot));
            if (visitor.visit(slot, StorageCodec.readFcb(block, offset, g, slot))) return slot;
        }
        return -1;
    }

    /**
     * Selecciona el primer slot ordinario libre.
     *
     * @return el primer slot ordinario libre
     * @throws IOException si falla la operación de entrada o salida
     * @throws CapacityExceeded si la capacidad disponible resulta insuficiente
     */
    public int freeSlot() throws IOException {
        int slot = scan((id, record) -> id > 0 && record == null);
        if (slot < 0) throw new CapacityExceeded("FCB table full");
        return slot;
    }

    /**
     * Recupera los registros activos de la tabla.
     *
     * @return registros por slot
     * @throws IOException si falla la operación de entrada o salida
     */
    public Fcb[] records() throws IOException {
        Fcb[] records = new Fcb[g.fcbCapacity()];
        scan((slot, record) -> {
            records[slot] = record;
            return false;
        });
        return records;
    }

    public record Chain(List<Integer> indices, List<Integer> data) {}

    /**
     * Recorre los index blocks y valida la longitud lógica.
     *
     * @param record registro FCB
     * @param bitmap mapa de asignación de los bloques globales
     * @param owners conjunto de bloques ya reclamados
     * @return cadena de índices y datos
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public Chain traverse(Fcb record, AllocationBitmap bitmap, BitSet owners) throws IOException {
        int expected = Math.toIntExact(Math.ceilDiv(record.size(), g.blockSize()));
        var indices = new ArrayList<Integer>();
        var data = new ArrayList<Integer>();
        int id = record.firstIndex();
        while (id != -1) {
            claim(id, bitmap, owners);
            indices.add(id);
            IndexBlock index = StorageCodec.readIndex(reader.read(id), g);
            if (index.references().size() > expected - data.size())
                throw new IllegalArgumentException("Index chain exceeds logical size");
            for (int ref : index.references()) claim(ref, bitmap, owners);
            data.addAll(index.references());
            id = index.next();
        }
        if (data.size() != expected) throw new IllegalArgumentException("Truncated index chain");
        return new Chain(indices, data);
    }

    /**
     * Registra el propietario y rechaza reclamaciones duplicadas.
     *
     * @param id identificador que se consulta
     * @param bitmap mapa de asignación de los bloques globales
     * @param owners conjunto de bloques ya reclamados
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    private static void claim(int id, AllocationBitmap bitmap, BitSet owners) {
        if (!bitmap.occupied(id) || owners.get(id)) throw new IllegalArgumentException("Free or multiply owned block");
        owners.set(id);
    }

    public record DiskUsage(int reserved, int indices, int directories, int files, int links, int free) {}

    /**
     * Reconcilia las cadenas y la Allocation Bitmap.
     *
     * @param bitmap mapa de asignación de los bloques globales
     * @return contabilidad física de los bloques
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public DiskUsage inspect(AllocationBitmap bitmap) throws IOException {
        var owners = new BitSet();
        int[] counts = new int[4];
        scan((id, record) -> {
            if (record != null) {
                Chain chain = traverse(record, bitmap, owners);
                counts[0] += chain.indices().size();
                counts[1 + record.type().ordinal()] += chain.data().size();
            }
            return false;
        });
        for (int id = g.firstAllocatable(); id < g.totalBlocks(); id++)
            if (bitmap.occupied(id) != owners.get(id)) throw new IllegalArgumentException("Orphan dynamic block");
        return new DiskUsage(g.firstAllocatable(), counts[0], counts[2], counts[1], counts[3],
                g.allocatableBlocks() - owners.cardinality());
    }

    /**
     * Lee el rango lógico mediante los bloques de la cadena.
     *
     * @param chain cadena indexada del recurso
     * @param offset desplazamiento inicial en bytes
     * @param length longitud solicitada
     * @return bytes del tramo solicitado
     * @throws IOException si falla la operación de entrada o salida
     */
    public byte[] read(Chain chain, long offset, int length) throws IOException {
        byte[] result = new byte[length];
        for (int copied = 0; copied < length;) {
            long at = offset + copied;
            int within = (int) (at % g.blockSize());
            int chunk = Math.min(length - copied, g.blockSize() - within);
            byte[] block = reader.read(chain.data().get(Math.toIntExact(at / g.blockSize())));
            System.arraycopy(block, within, result, copied, chunk);
            copied += chunk;
        }
        return result;
    }
}
