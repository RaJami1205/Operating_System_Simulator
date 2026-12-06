/*
 * Representa el vínculo entre un nombre local y el FCB hijo. Centraliza las invariantes de nombres
 * y longitudes UTF-8 de D03.
 */
package io.github.rajami1205.filesystem.model.disk;

import java.nio.charset.StandardCharsets;

public record DirectoryEntry(int child, String name) {
    /**
     * Valida el identificador de hijo y el nombre de la entrada.
     *
     * @param child identificador del FCB hijo
     * @param name nombre exacto que se procesa
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public DirectoryEntry {
        if (child <= 0) throw new IllegalArgumentException("Invalid ordinary child slot");
        validateName(name);
    }

    /**
     * Valida el nombre literal y su longitud UTF-8.
     *
     * @param name nombre exacto que se procesa
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public static void validateName(String name) {
        utf8Length(name, 255);
        if (name.isEmpty() || name.equals(".") || name.equals("..")
                || name.codePoints().anyMatch(c -> Character.isISOControl(c) || c == '/' || c == '\\'
                    || c == '*' || c == '?'))
            throw new IllegalArgumentException("Invalid directory entry name");
    }

    /**
     * Calcula la longitud UTF-8 rechazando texto mal formado.
     *
     * @param text texto que se procesa
     * @param limit límite de tiempo de la operación
     * @return la longitud UTF-8 rechazando texto mal formado
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public static int utf8Length(String text, int limit) {
        // Cada unidad UTF-16 válida requiere al menos un byte UTF-8.
        if (text.length() > limit || !StandardCharsets.UTF_8.newEncoder().canEncode(text))
            throw new IllegalArgumentException("Invalid or overlong UTF-8 text");
        int length = text.getBytes(StandardCharsets.UTF_8).length;
        if (length > limit) throw new IllegalArgumentException("UTF-8 byte limit exceeded");
        return length;
    }
}
