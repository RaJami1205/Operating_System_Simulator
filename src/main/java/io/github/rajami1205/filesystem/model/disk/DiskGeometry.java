/*
 * Calcula la ubicación y capacidad de las regiones D01. Proporciona las conversiones entre bytes,
 * sectores y bloques globales.
 */
package io.github.rajami1205.filesystem.model.disk;

/**
 * Los inicios y longitudes de región usan bloques globales salvo los valores expresados
 * explícitamente en sectores o bytes.
 */
public record DiskGeometry(long diskBytes, int blockSize) {
    public static final int SECTOR_BYTES = 512;
    public static final int BITMAP_START = 2;
    public static final int USER_COUNT = 128, USER_BYTES = 256;
    public static final int GROUP_COUNT = 64, GROUP_BYTES = 128;
    public static final int FCB_BYTES = 128;

    /**
     * Valida el tamaño del disco, del bloque y su alineación.
     *
     * @param diskBytes capacidad del disco en bytes
     * @param blockSize tamaño del bloque en bytes
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public DiskGeometry {
        if (blockSize != 512 && blockSize != 1024 && blockSize != 2048 && blockSize != 4096)
            throw new IllegalArgumentException("Unsupported block size");
        if (diskBytes < (1L << 20) || diskBytes > (1L << 30) || diskBytes % blockSize != 0)
            throw new IllegalArgumentException("Invalid disk capacity or alignment");
    }

    /**
     * Calcula el número total de bloques.
     *
     * @return el número total de bloques
     */
    public int totalBlocks() { return Math.toIntExact(diskBytes / blockSize); }
    /**
     * Calcula el número total de sectores LBA.
     *
     * @return el número total de sectores LBA
     */
    public int totalSectors() { return Math.toIntExact(diskBytes / SECTOR_BYTES); }
    /**
     * Calcula el LBA inicial de la partición.
     *
     * @return el LBA inicial de la partición
     */
    public int startLba() { return blockSize / SECTOR_BYTES; }
    /**
     * Calcula la longitud de la partición en sectores.
     *
     * @return la longitud de la partición en sectores
     */
    public int partitionSectors() { return totalSectors() - startLba(); }
    /**
     * Calcula los bytes útiles de la Allocation Bitmap.
     *
     * @return los bytes útiles de la Allocation Bitmap
     */
    public int bitmapBytes() { return Math.ceilDiv(totalBlocks(), 8); }
    /**
     * Calcula los bloques reservados para el bitmap.
     *
     * @return los bloques reservados para el bitmap
     */
    public int bitmapBlocks() { return blocksFor(bitmapBytes()); }
    /**
     * Calcula la longitud física de la región bitmap.
     *
     * @return la longitud física de la región bitmap
     */
    public long bitmapRegionBytes() { return (long) bitmapBlocks() * blockSize; }
    /**
     * Localiza el inicio de la tabla de usuarios.
     *
     * @return el inicio de la tabla de usuarios
     */
    public int userStart() { return BITMAP_START + bitmapBlocks(); }
    /**
     * Calcula los bloques reservados para usuarios.
     *
     * @return los bloques reservados para usuarios
     */
    public int userBlocks() { return blocksFor((long) USER_COUNT * USER_BYTES); }
    /**
     * Localiza el inicio de la tabla de grupos.
     *
     * @return el inicio de la tabla de grupos
     */
    public int groupStart() { return userStart() + userBlocks(); }
    /**
     * Calcula los bloques reservados para grupos.
     *
     * @return los bloques reservados para grupos
     */
    public int groupBlocks() { return blocksFor((long) GROUP_COUNT * GROUP_BYTES); }
    /**
     * Localiza el inicio de la tabla FCB.
     *
     * @return el inicio de la tabla FCB
     */
    public int fcbStart() { return groupStart() + groupBlocks(); }
    /**
     * Calcula la cantidad de slots FCB.
     *
     * @return la cantidad de slots FCB
     */
    public int fcbCapacity() { return Math.toIntExact(Math.clamp(diskBytes / 4096, 128L, 16384L)); }
    /**
     * Calcula los bloques reservados para la tabla FCB.
     *
     * @return los bloques reservados para la tabla FCB
     */
    public int fcbBlocks() { return blocksFor((long) fcbCapacity() * FCB_BYTES); }
    /**
     * Localiza el primer bloque del área dinámica.
     *
     * @return el primer bloque del área dinámica
     */
    public int firstAllocatable() { return fcbStart() + fcbBlocks(); }
    /**
     * Calcula el número de bloques dinámicos.
     *
     * @return el número de bloques dinámicos
     */
    public int allocatableBlocks() { return totalBlocks() - firstAllocatable(); }

    /**
     * Convierte el identificador global en desplazamiento de bytes.
     *
     * @param block bloque que se consulta
     * @return desplazamiento inicial del bloque en bytes
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public long offset(int block) {
        if (block < 0 || block >= totalBlocks()) throw new IllegalArgumentException("Invalid block ID: " + block);
        return (long) block * blockSize;
    }

    /**
     * Redondea la longitud hacia arriba a bloques completos.
     *
     * @param bytes cantidad o contenido en bytes de la operación
     * @return cantidad de bloques necesarios para cubrir la longitud
     */
    private int blocksFor(long bytes) { return Math.toIntExact(Math.ceilDiv(bytes, blockSize)); }
}
