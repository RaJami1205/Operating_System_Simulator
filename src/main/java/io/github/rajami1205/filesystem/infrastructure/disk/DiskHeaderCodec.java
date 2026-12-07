/*
 * Codifica y valida Master Boot Record y Superblock del Virtual Disk. Contrasta los descriptores
 * persistidos con la geometría calculada.
 */
package io.github.rajami1205.filesystem.infrastructure.disk;

import io.github.rajami1205.filesystem.model.disk.DiskGeometry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

final class DiskHeaderCodec {
    private static final int STATUS = 208;

    /**
     * Prepara el Superblock que publica el estado FORMATTED.
     *
     * @param candidate estado candidato que se comprueba
     * @throws IllegalStateException si el estado actual impide completar la operación
     */
    static void preparePublication(byte[] candidate) {
        var b = ByteBuffer.wrap(candidate).order(ByteOrder.LITTLE_ENDIAN);
        if (b.getInt(STATUS) != 0) throw new IllegalStateException("Expected INCOMPLETE image");
        b.putInt(STATUS, 1);
    }
    /** Impide construir el codec de encabezados. */
    private DiskHeaderCodec() {}

    record Header(UUID uuid, String volume, long createdMillis, boolean formatted) {}

    /**
     * Descubre la geometría a partir de la entrada de partición.
     *
     * @param sector sector de la imagen
     * @param actualLength longitud física observada
     * @return geometría del volumen
     * @throws IOException si falla la operación de entrada o salida
     */
    static DiskGeometry discover(byte[] sector, long actualLength) throws IOException {
        var input = ByteBuffer.wrap(sector).order(ByteOrder.LITTLE_ENDIAN);
        long lba = Integer.toUnsignedLong(input.getInt(454));
        if (lba != 1 && lba != 2 && lba != 4 && lba != 8) throw new IOException("Invalid partition start LBA");
        try {
            return new DiskGeometry(actualLength, Math.toIntExact(lba * DiskGeometry.SECTOR_BYTES));
        } catch (IllegalArgumentException ex) {
            throw new IOException("Invalid image length", ex);
        }
    }

    /**
     * Construye el bloque del Master Boot Record.
     *
     * @param g geometría del Virtual Disk
     * @param uuid identificador del volumen
     * @return bytes del bloque del Master Boot Record
     */
    static byte[] mbr(DiskGeometry g, UUID uuid) {
        var b = ByteBuffer.allocate(g.blockSize()).order(ByteOrder.LITTLE_ENDIAN);
        b.put("OSFSIMG1".getBytes(StandardCharsets.US_ASCII)).putInt(1);
        putUuid(b, 12, uuid);
        b.put(446, (byte) 0x80).put(450, (byte) 0xDA);
        b.putInt(454, g.startLba()).putInt(458, g.partitionSectors());
        b.put(510, (byte) 0x55).put(511, (byte) 0xAA);
        return b.array();
    }

    /**
     * Construye el bloque del Superblock.
     *
     * @param g geometría del Virtual Disk
     * @param header campos del encabezado
     * @return bytes del bloque del Superblock
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    static byte[] superblock(DiskGeometry g, Header header) throws IOException {
        if (header.volume().length() > 64) throw new IllegalArgumentException("Volume name exceeds 64 bytes");
        var name = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(header.volume()));
        if (name.remaining() > 64) throw new IllegalArgumentException("Volume name exceeds 64 bytes");
        var b = ByteBuffer.allocate(g.blockSize()).order(ByteOrder.LITTLE_ENDIAN);
        b.put("OSFSVOL1".getBytes(StandardCharsets.US_ASCII)).putInt(1).putInt(256);
        b.putInt(g.blockSize()).putInt(1).putLong(g.diskBytes());
        b.putInt(g.startLba()).putInt(g.partitionSectors()).putInt(g.totalBlocks()).putInt(g.firstAllocatable());
        b.putInt(DiskGeometry.BITMAP_START).putInt(g.bitmapBlocks());
        b.putInt(g.userStart()).putInt(g.userBlocks()).putInt(DiskGeometry.USER_BYTES).putInt(DiskGeometry.USER_COUNT);
        b.putInt(g.groupStart()).putInt(g.groupBlocks()).putInt(DiskGeometry.GROUP_BYTES).putInt(DiskGeometry.GROUP_COUNT);
        b.putInt(g.fcbStart()).putInt(g.fcbBlocks()).putInt(DiskGeometry.FCB_BYTES).putInt(g.fcbCapacity());
        putUuid(b, 112, header.uuid());
        b.position(128).putShort((short) name.remaining()).put(name);
        b.putLong(200, header.createdMillis()).putInt(STATUS, header.formatted() ? 1 : 0);
        return b.array();
    }

    /**
     * Escribe el UUID en el orden hexadecimal de sus octetos.
     *
     * @param buffer buffer de transferencia
     * @param offset desplazamiento inicial en bytes
     * @param uuid identificador del volumen
     */
    private static void putUuid(ByteBuffer buffer, int offset, UUID uuid) {
        buffer.duplicate().order(ByteOrder.BIG_ENDIAN).position(offset)
                .putLong(uuid.getMostSignificantBits()).putLong(uuid.getLeastSignificantBits());
    }

    /**
     * Contrasta los encabezados con la geometría y longitud reales.
     *
     * @param g geometría del Virtual Disk
     * @param mbr bloque del Master Boot Record
     * @param superblock bloque del Superblock
     * @return encabezado del volumen
     * @throws IOException si falla la operación de entrada o salida
     */
    static Header validate(DiskGeometry g, byte[] mbr, byte[] superblock) throws IOException {
        var id = ByteBuffer.wrap(mbr).order(ByteOrder.BIG_ENDIAN);
        UUID uuid = new UUID(id.getLong(12), id.getLong(20));
        var b = ByteBuffer.wrap(superblock).order(ByteOrder.LITTLE_ENDIAN);
        int size = Short.toUnsignedInt(b.getShort(128));
        int status = b.getInt(STATUS);
        if (size > 64 || (status != 0 && status != 1)) throw new IOException("Invalid volume name length or status");
        String name = StandardCharsets.UTF_8.newDecoder().decode(b.slice(130, size)).toString();
        Header header = new Header(uuid, name, b.getLong(200), status == 1);
        // La codificación canónica comprueba campos fijos, descriptores, UUID y bytes reservados.
        if (!Arrays.equals(mbr, mbr(g, uuid))) throw new IOException("Invalid MBR or partition geometry");
        if (!Arrays.equals(superblock, superblock(g, header))) throw new IOException("Invalid Superblock");
        return header;
    }
}
