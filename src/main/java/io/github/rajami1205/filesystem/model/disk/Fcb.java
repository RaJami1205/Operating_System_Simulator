/*
 * Representa el File Control Block activo con permisos, identidad, timestamps y cabecera de la
 * cadena de índices.
 */
package io.github.rajami1205.filesystem.model.disk;

/** Registro activo. Un slot libre carece de FCB. */
public record Fcb(Type type, int mode, int id, int owner, int group, int parent, int firstIndex,
                  long size, long created, long modified) {
    public enum Type { FILE, DIRECTORY, SYMBOLIC_LINK }

    /**
     * Valida los campos del File Control Block.
     *
     * @param type tipo que selecciona la operación
     * @param mode modo aplicable a la operación
     * @param id identificador que se consulta
     * @param owner propietario del recurso
     * @param group grupo asociado
     * @param parent directorio padre
     * @param firstIndex identificador del primer index block
     * @param size tamaño del recurso
     * @param created timestamp de creación
     * @param modified timestamp de modificación
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public Fcb {
        if (type == null || mode < 0 || mode > 63 || id < 0 || owner < 0 || owner >= DiskGeometry.USER_COUNT
                || group < 0 || group >= DiskGeometry.GROUP_COUNT || parent < 0 || size < 0
                || firstIndex < -1 || (size == 0) != (firstIndex == -1))
            throw new IllegalArgumentException("Invalid active FCB");
        if (id == 0 && (parent != 0 || type != Type.DIRECTORY || owner != 0))
            throw new IllegalArgumentException("Invalid root FCB");
    }

    /**
     * Contrasta el registro con los límites de la geometría.
     *
     * @param g geometría del Virtual Disk
     * @param slot posición del registro en la tabla
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public void validate(DiskGeometry g, int slot) {
        if (id != slot || id >= g.fcbCapacity() || parent >= g.fcbCapacity()
                || firstIndex != -1 && (firstIndex < g.firstAllocatable() || firstIndex >= g.totalBlocks()))
            throw new IllegalArgumentException("FCB outside geometry or wrong slot");
        long data = Math.ceilDiv(size, g.blockSize());
        long indices = Math.ceilDiv(data, IndexBlock.capacity(g));
        if (data + indices > g.allocatableBlocks()) throw new IllegalArgumentException("Impossible content size");
    }

    /**
     * Representa el modo mediante dos dígitos octales. Representa propietario y grupo como permisos
     * rwx y modo octal, por ejemplo rwxr-x 75.
     *
     * @param mode máscara de permisos de propietario y grupo
     * @return modo en formato octal
     */
    public static String modeText(int mode) {
        int ownerBits = mode >> 3;
        int groupBits = mode & 7;
        return permissionText(ownerBits) + permissionText(groupBits) + " " + ownerBits + groupBits;
    }

    /**
     * Representa los bits de permiso como texto.
     *
     * @param bits bits de asignación o permisos
     * @return permisos de propietario y grupo en formato legible
     */
    private static String permissionText(int bits) {
        String read = (bits & 4) != 0 ? "r" : "-";
        String write = (bits & 2) != 0 ? "w" : "-";
        String execute = (bits & 1) != 0 ? "x" : "-";
        return read + write + execute;
    }

    /**
     * Construye la versión con la nueva asignación y timestamp.
     *
     * @param first primer elemento del intervalo
     * @param length longitud solicitada
     * @param time instante compartido por la operación
     * @return FCB del recurso
     */
    public Fcb replace(int first, long length, long time) {
        return new Fcb(type, mode, id, owner, group, parent, first, length, created, time);
    }
}
