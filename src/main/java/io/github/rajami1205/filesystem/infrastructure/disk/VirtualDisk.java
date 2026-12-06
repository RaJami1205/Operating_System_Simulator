/*
 * Gestiona el canal físico y el FileLock del Virtual Disk. Inicializa y valida las regiones D01 y
 * completa las transferencias posicionales.
 */
package io.github.rajami1205.filesystem.infrastructure.disk;

import io.github.rajami1205.filesystem.model.disk.AllocationBitmap;
import io.github.rajami1205.filesystem.model.disk.DiskGeometry;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Acceso estructural exclusivo a la imagen. Cerrar el canal libera el FileLock del archivo completo. */
public final class VirtualDisk implements AutoCloseable {
    // En algunos hosts, cerrar otro canal del mismo archivo puede liberar los locks del proceso.
    private static final Set<VirtualDisk> OPEN = new HashSet<>();
    private record PhysicalIdentity(FileSystem filesystem, Object key) {
        /**
         * Obtiene la identidad física del archivo indicado.
         *
         * @param path ruta de la imagen en el host
         * @return identidad física de la imagen
         * @throws IOException si falla la operación de entrada o salida
         */
        static PhysicalIdentity read(Path path) throws IOException {
            return new PhysicalIdentity(path.getFileSystem(),
                    Files.readAttributes(path, BasicFileAttributes.class).fileKey());
        }
    }

    private final PhysicalIdentity identity;
    private final FileChannel channel;
    private final DiskGeometry geometry;

    public record Owner(Path path, UUID uuid) {}
    private final Owner owner;

    /**
     * Obtiene la identidad del propietario físico.
     *
     * @return identidad del propietario del volumen
     */
    public Owner owner() { return owner; }

    /**
     * Asocia canal, FileLock y encabezados al Virtual Disk.
     *
     * @param identity identidad física del archivo
     * @param channel canal propietario de la imagen
     * @param geometry geometría validada del disco
     * @param owner propietario del recurso
     */
    private VirtualDisk(PhysicalIdentity identity, FileChannel channel, DiskGeometry geometry, Owner owner) {
        this.owner = owner;
        this.identity = identity;
        this.channel = channel;
        this.geometry = geometry;
    }

    /**
     * Crea exclusivamente la imagen e inicializa sus regiones.
     *
     * @param path ruta de la imagen en el host
     * @param geometry geometría validada del disco
     * @param volume nombre del volumen
     * @return imagen abierta bajo FileLock
     * @throws IOException si falla la operación de entrada o salida
     */
    public static synchronized VirtualDisk create(Path path, DiskGeometry geometry, String volume) throws IOException {
        var header = new DiskHeaderCodec.Header(UUID.randomUUID(), volume, System.currentTimeMillis(), false);
        byte[] superblock = DiskHeaderCodec.superblock(geometry, header);
        byte[] mbr = DiskHeaderCodec.mbr(geometry, header.uuid());
        Path absolute = path.toAbsolutePath();
        FileChannel ch = FileChannel.open(absolute, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.READ, StandardOpenOption.WRITE);
        try {
            lock(ch);
            // CREATE_NEW crea un archivo distinto incluso si el proveedor carece de claves de archivo.
            PhysicalIdentity identity = PhysicalIdentity.read(absolute);
            transfer(ch, geometry.diskBytes() - 1, ByteBuffer.allocate(1), true);
            transfer(ch, 0, ByteBuffer.wrap(mbr), true);
            transfer(ch, geometry.offset(1), ByteBuffer.wrap(superblock), true);
            transfer(ch, geometry.offset(DiskGeometry.BITMAP_START),
                    ByteBuffer.wrap(AllocationBitmap.initial(geometry).bytes()), true);
            var zero = ByteBuffer.allocate(geometry.blockSize());
            for (int block = geometry.userStart(); block < geometry.firstAllocatable(); block++) {
                transfer(ch, geometry.offset(block), zero.clear(), true);
            }
            if (ch.size() != geometry.diskBytes()) throw new IOException("Unexpected image length");
            ch.force(true);
            if (!identity.equals(PhysicalIdentity.read(absolute))) throw new IOException("Image changed during creation");
            VirtualDisk disk = new VirtualDisk(identity, ch, geometry, new Owner(absolute.toRealPath(), header.uuid()));
            OPEN.add(disk);
            return disk;
        } catch (IOException | RuntimeException | Error failure) {
            // La ruta puede haber cambiado desde CREATE_NEW y no identifica por sí sola el archivo que se debe eliminar.
            closeAfterFailure(ch, failure);
            throw failure;
        }
    }

    /**
     * Abre la imagen bajo FileLock y valida el layout persistido.
     *
     * @param path ruta de la imagen en el host
     * @return imagen abierta bajo FileLock
     * @throws IOException si falla la operación de entrada o salida
     */
    public static synchronized VirtualDisk open(Path path) throws IOException {
        Path real = path.toRealPath();
        // El espacio de nombres del host debe permanecer estable al adquirir el canal. Java NIO
        // no vincula atómicamente los atributos de una ruta con el canal abierto.
        PhysicalIdentity identity = PhysicalIdentity.read(real);
        for (VirtualDisk held : OPEN) {
            if (identity.filesystem() != held.identity.filesystem()
                    || identity.key() == null || held.identity.key() == null)
                throw new IOException("Cannot distinguish image from an active owner");
            if (identity.equals(held.identity)) throw new IOException("Image already open");
        }
        FileChannel ch = FileChannel.open(real, StandardOpenOption.READ, StandardOpenOption.WRITE);
        try {
            lock(ch);
            if (!identity.equals(PhysicalIdentity.read(real))) throw new IOException("Image changed during open");
            byte[] sector = new byte[DiskGeometry.SECTOR_BYTES];
            transfer(ch, 0, ByteBuffer.wrap(sector), false);
            DiskGeometry geometry = DiskHeaderCodec.discover(sector, ch.size());
            var mbr = ByteBuffer.allocate(geometry.blockSize());
            var superblock = ByteBuffer.allocate(geometry.blockSize());
            transfer(ch, 0, mbr, false);
            transfer(ch, geometry.offset(1), superblock, false);
            var header = DiskHeaderCodec.validate(geometry, mbr.array(), superblock.array());
            VirtualDisk disk = new VirtualDisk(identity, ch, geometry, new Owner(real, header.uuid()));
            disk.readBitmap();
            OPEN.add(disk);
            return disk;
        } catch (IOException | RuntimeException | Error failure) {
            closeAfterFailure(ch, failure);
            throw failure;
        }
    }

    /**
     * Adquiere la exclusión sobre el archivo físico.
     *
     * @param channel canal propietario de la imagen
     * @throws IOException si falla la operación de entrada o salida
     */
    private static void lock(FileChannel channel) throws IOException {
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) throw new IOException("Image already locked");
        } catch (OverlappingFileLockException ex) {
            throw new IOException("Image already locked", ex);
        }
    }

    /**
     * Cierra los recursos adquiridos conservando el fallo principal.
     *
     * @param channel canal propietario de la imagen
     * @param failure fallo que se debe conservar
     */
    private static void closeAfterFailure(FileChannel channel, Throwable failure) {
        try {
            channel.close();
        } catch (IOException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    /**
     * Obtiene la geometría validada.
     *
     * @return geometría del volumen
     */
    public DiskGeometry geometry() { return geometry; }

    /**
     * Consulta el estado de formato persistido.
     *
     * @return true si el volumen figura como FORMATTED
     * @throws IOException si falla la operación de entrada o salida
     */
    public boolean formatted() throws IOException {
        var header = DiskHeaderCodec.validate(geometry, readBlock(0), readBlock(1));
        if (!owner.uuid().equals(header.uuid())) throw new IOException("Disk UUID changed under ownership");
        return header.formatted();
    }

    /**
     * Obtiene los metadatos del volumen.
     *
     * @return nombre del volumen
     * @throws IOException si falla la operación de entrada o salida
     */
    public String volume() throws IOException {
        var header = DiskHeaderCodec.validate(geometry, readBlock(0), readBlock(1));
        return header.volume();
    }

    /**
     * Prepara el bloque que publica el formato completo. Sólo prepara una imagen privada. La
     * autoridad de formato controla validación y persistencia.
     *
     * @param candidate estado candidato que se comprueba
     */
    public static void prepareSuperblockPublication(byte[] candidate) {
        DiskHeaderCodec.preparePublication(candidate);
    }

    /**
     * Fuerza la persistencia de las escrituras.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
    public void flush() throws IOException { channel.force(false); }

    /**
     * Lee un bloque físico completo.
     *
     * @param block bloque que se consulta
     * @return bytes de un bloque físico completo
     * @throws IOException si falla la operación de entrada o salida
     */
    public byte[] readBlock(int block) throws IOException {
        long offset = geometry.offset(block);
        byte[] bytes = new byte[geometry.blockSize()];
        transfer(channel, offset, ByteBuffer.wrap(bytes), false);
        return bytes;
    }

    /**
     * Escribe un bloque físico completo.
     *
     * @param block bloque que se consulta
     * @param bytes bytes de la representación binaria
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public void writeBlock(int block, byte[] bytes) throws IOException {
        long offset = geometry.offset(block);
        if (bytes.length != geometry.blockSize()) throw new IllegalArgumentException("Expected a complete block");
        transfer(channel, offset, ByteBuffer.wrap(bytes), true);
    }

    /**
     * Carga y valida la Allocation Bitmap.
     *
     * @return mapa de asignación
     * @throws IOException si falla la operación de entrada o salida
     */
    public AllocationBitmap readBitmap() throws IOException {
        byte[] bytes = new byte[Math.toIntExact(geometry.bitmapRegionBytes())];
        transfer(channel, geometry.offset(DiskGeometry.BITMAP_START), ByteBuffer.wrap(bytes), false);
        try {
            return AllocationBitmap.decode(geometry, bytes);
        } catch (IllegalArgumentException ex) {
            throw new IOException("Invalid allocation bitmap", ex);
        }
    }

    /**
     * Completa la transferencia posicional incluso ante operaciones parciales.
     *
     * @param channel canal propietario de la imagen
     * @param position posición en el canal
     * @param buffer buffer de transferencia
     * @param write indica si se requiere escritura
     * @throws IOException si falla la operación de entrada o salida
     */
    private static void transfer(FileChannel channel, long position, ByteBuffer buffer, boolean write) throws IOException {
        while (buffer.hasRemaining()) {
            int n = write ? channel.write(buffer, position) : channel.read(buffer, position);
            if (n < 0) throw new EOFException("Truncated image");
            if (n == 0) throw new IOException("File transfer made no progress");
            position += n;
        }
    }

    /**
     * Libera el FileLock y cierra el canal propietario.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
    @Override public void close() throws IOException {
        synchronized (VirtualDisk.class) {
            try {
                channel.close();
            } finally {
                if (!channel.isOpen()) OPEN.remove(this);
            }
        }
    }
}
