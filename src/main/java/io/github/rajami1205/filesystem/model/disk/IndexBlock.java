/*
 * Modela un eslabón de Chained Indexed Allocation. Valida la capacidad y el dominio de sus
 * referencias a bloques dinámicos.
 */
package io.github.rajami1205.filesystem.model.disk;

import java.util.List;

public record IndexBlock(int next, List<Integer> references) {
    /**
     * Conserva la secuencia de referencias del index block.
     *
     * @param next posición o referencia siguiente
     * @param references referencias a bloques de datos
     */
    public IndexBlock {
        references = List.copyOf(references);
    }

    /**
     * Calcula las referencias disponibles por bloque.
     *
     * @param g geometría del Virtual Disk
     * @return las referencias disponibles por bloque
     */
    public static int capacity(DiskGeometry g) { return (g.blockSize() - 16) / 4; }

    /**
     * Comprueba la continuidad, referencias y capacidad del índice.
     *
     * @param g geometría del Virtual Disk
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public void validate(DiskGeometry g) {
        int count = references.size();
        if (count < 1 || count > capacity(g) || next != -1 && count != capacity(g))
            throw new IllegalArgumentException("Invalid index reference count");
        if (next != -1) validateId(g, next);
        for (int id : references) validateId(g, id);
    }

    /**
     * Exige que el identificador pertenezca al área dinámica.
     *
     * @param g geometría del Virtual Disk
     * @param id identificador que se consulta
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    private static void validateId(DiskGeometry g, int id) {
        if (id < g.firstAllocatable() || id >= g.totalBlocks())
            throw new IllegalArgumentException("Invalid dynamic block ID: " + id);
    }
}
