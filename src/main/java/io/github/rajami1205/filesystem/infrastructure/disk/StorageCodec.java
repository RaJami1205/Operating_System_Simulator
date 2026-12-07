/*
 * Implementa el formato Little Endian de los registros FCB y bloques IDX1 que utiliza
 * IndexedLayout.
 */
package io.github.rajami1205.filesystem.infrastructure.disk;

import io.github.rajami1205.filesystem.model.disk.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;

public final class StorageCodec {
    /** Impide construir el codec de asignación. */
    private StorageCodec() {}

    /**
     * Crea una vista Little Endian de los bytes.
     *
     * @param bytes bytes de la representación binaria
     * @param offset desplazamiento inicial en bytes
     * @param size tamaño del recurso
     * @return vista del buffer binario
     */
    private static ByteBuffer buffer(byte[] bytes, int offset, int size) {
        return ByteBuffer.wrap(bytes, offset, size).slice().order(ByteOrder.LITTLE_ENDIAN);
    }

    /**
     * Decodifica el registro FCB de la posición indicada.
     *
     * @param block bloque que se consulta
     * @param offset desplazamiento inicial en bytes
     * @param g geometría del Virtual Disk
     * @param slot posición del registro en la tabla
     * @return FCB del recurso
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public static Fcb readFcb(byte[] block, int offset, DiskGeometry g, int slot) {
        ByteBuffer b = buffer(block, offset, DiskGeometry.FCB_BYTES);
        int state = b.get();
        if (state == 0) {
            requireZero(b);
            return null;
        }
        int type = b.get();
        if (state != 1 || type < 1 || type > 3) throw new IllegalArgumentException("Unknown FCB state/type");
        Fcb record = new Fcb(Fcb.Type.values()[type - 1], Short.toUnsignedInt(b.getShort()), b.getInt(),
                b.getInt(), b.getInt(), b.getInt(), b.getInt(), b.getLong(), b.getLong(), b.getLong());
        if (b.getLong() != -1) throw new IllegalArgumentException("Invalid access timestamp");
        requireZero(b);
        record.validate(g, slot);
        return record;
    }

    /**
     * Exige bytes cero en el área reservada.
     *
     * @param b buffer de datos binarios
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    private static void requireZero(ByteBuffer b) {
        while (b.hasRemaining()) if (b.get() != 0) throw new IllegalArgumentException("Nonzero reserved byte");
    }

    /**
     * Codifica el FCB conservando el resto del bloque.
     *
     * @param block bloque que se consulta
     * @param offset desplazamiento inicial en bytes
     * @param record registro FCB
     */
    public static void writeFcb(byte[] block, int offset, Fcb record) {
        Arrays.fill(block, offset, offset + DiskGeometry.FCB_BYTES, (byte) 0);
        if (record == null) return;
        buffer(block, offset, DiskGeometry.FCB_BYTES).put((byte) 1).put((byte) (record.type().ordinal() + 1))
                .putShort((short) record.mode()).putInt(record.id()).putInt(record.owner()).putInt(record.group())
                .putInt(record.parent()).putInt(record.firstIndex()).putLong(record.size()).putLong(record.created())
                .putLong(record.modified()).putLong(-1);
    }

    private static final int IDX1 = 0x31584449;

    /**
     * Decodifica un index block y valida sus referencias.
     *
     * @param bytes bytes de la representación binaria
     * @param g geometría del Virtual Disk
     * @return bloque de índice decodificado
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public static IndexBlock readIndex(byte[] bytes, DiskGeometry g) {
        ByteBuffer b = buffer(bytes, 0, g.blockSize());
        if (b.getInt() != IDX1) throw new IllegalArgumentException("Missing IDX1");
        int next = b.getInt();
        int count = b.getInt();
        if (count < 1 || count > IndexBlock.capacity(g) || b.getInt() != 0)
            throw new IllegalArgumentException("Malformed index header");
        var refs = new ArrayList<Integer>(count);
        for (int i = 0; i < count; i++) refs.add(b.getInt());
        while (b.hasRemaining()) if (b.getInt() != -1) throw new IllegalArgumentException("Invalid unused pointer");
        var index = new IndexBlock(next, refs);
        index.validate(g);
        return index;
    }

    /**
     * Codifica el encabezado IDX1 y las referencias del índice.
     *
     * @param bytes bytes de la representación binaria
     * @param index posición del elemento
     * @param g geometría del Virtual Disk
     */
    public static void writeIndex(byte[] bytes, IndexBlock index, DiskGeometry g) {
        index.validate(g);
        ByteBuffer b = buffer(bytes, 0, g.blockSize());
        b.putInt(IDX1).putInt(index.next()).putInt(index.references().size()).putInt(0);
        for (int id : index.references()) b.putInt(id);
        while (b.hasRemaining()) b.putInt(-1);
    }
}
