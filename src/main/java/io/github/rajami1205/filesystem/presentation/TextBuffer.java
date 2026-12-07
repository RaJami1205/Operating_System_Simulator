/*
 * Mantiene líneas, posición del cursor y presupuesto UTF-8 del editor. Conserva límites de code
 * points durante la edición local.
 */
package io.github.rajami1205.filesystem.presentation;

import java.util.ArrayList;
import java.util.List;

/**
 * Buffer de note formado por líneas y cursor. La columna mide unidades UTF-16 y siempre cae en
 * un límite de code point. El texto se reconstruye con sus saltos originales.
 */
final class TextBuffer {
    private final List<StringBuilder> lines = new ArrayList<>();
    private int bytes;
    private int row;
    private int column;

    /**
     * Inicializa las líneas y el cursor con el contenido original.
     *
     * @param text texto que se procesa
     * @throws IllegalArgumentException si el contenido inicial supera 1 MiB en UTF-8
     */
    TextBuffer(String text) {
        bytes = utf8Size(text);
        if (bytes > Editor.MAX_BYTES) throw new IllegalArgumentException("El texto supera 1 MiB");
        for (String line : text.split("\n", -1)) {
            lines.add(new StringBuilder(line));
        }
    }

    /**
     * Reconstruye el texto con separadores de línea.
     *
     * @return el texto con separadores de línea
     */
    String text() {
        var text = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) {
                text.append('\n');
            }
            text.append(lines.get(i));
        }
        return text.toString();
    }

    /**
     * Obtiene la fila del cursor.
     *
     * @return la fila del cursor
     */
    int row() {
        return row;
    }

    /**
     * Obtiene la columna del cursor.
     *
     * @return la columna del cursor
     */
    int column() {
        return column;
    }

    /**
     * Obtiene el número de líneas.
     *
     * @return el número de líneas
     */
    int lineCount() {
        return lines.size();
    }

    /**
     * Obtiene la línea solicitada.
     *
     * @param index posición del elemento
     * @return la línea solicitada
     */
    String line(int index) {
        return lines.get(index).toString();
    }

    /**
     * Obtiene la línea del cursor.
     *
     * @return línea editable del cursor
     */
    private StringBuilder current() {
        return lines.get(row);
    }

    // Edición.

    /**
     * Calcula la longitud codificada en UTF-8.
     *
     * @param text texto que se procesa
     * @return la longitud codificada en UTF-8
     */
    static int utf8Size(String text) {
        return text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }

    /**
     * Inserta texto dentro del presupuesto del documento.
     *
     * @param text texto que se procesa
     * @return true si el texto cabe y se incorporó al buffer
     */
    boolean insert(String text) {
        int extra = utf8Size(text);
        if (extra > Editor.MAX_BYTES - bytes) return false;
        bytes += extra;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                splitLine();
            } else {
                current().insert(column, c);
                column++;
            }
        }
        return true;
    }

    /**
     * Inserta un salto de línea si queda capacidad.
     *
     * @return true si se incorporó el salto de línea
     */
    boolean newline() { return insert("\n"); }

    /** Divide la línea en la posición del cursor. */
    private void splitLine() {
        StringBuilder line = current();
        String rest = line.substring(column);
        line.setLength(column);
        row++;
        lines.add(row, new StringBuilder(rest));
        column = 0;
    }

    /**
     * Borra el carácter anterior o une líneas. Borra el code point anterior o une la línea con la
     * previa.
     */
    void backspace() {
        if (column > 0) {
            int start = current().offsetByCodePoints(column, -1);
            bytes -= utf8Size(current().substring(start, column));
            current().delete(start, column);
            column = start;
        } else if (row > 0) {
            bytes--;
            StringBuilder removed = lines.remove(row);
            row--;
            column = current().length();
            current().append(removed);
        }
    }

    /**
     * Borra el carácter siguiente o une líneas. Borra el code point siguiente o une la línea con la
     * posterior.
     */
    void delete() {
        StringBuilder line = current();
        if (column < line.length()) {
            int end = line.offsetByCodePoints(column, 1);
            bytes -= utf8Size(line.substring(column, end));
            line.delete(column, end);
        } else if (row + 1 < lines.size()) {
            bytes--;
            line.append(lines.remove(row + 1));
        }
    }

    // Movimiento.

    /** Mueve el cursor al carácter anterior. */
    void left() {
        if (column > 0) {
            column = current().offsetByCodePoints(column, -1);
        } else if (row > 0) {
            row--;
            column = current().length();
        }
    }

    /** Mueve el cursor al carácter siguiente. */
    void right() {
        if (column < current().length()) {
            column = current().offsetByCodePoints(column, 1);
        } else if (row + 1 < lines.size()) {
            row++;
            column = 0;
        }
    }

    /**
     * Desplaza el cursor entre filas. Un desplazamiento negativo sube. Conserva la columna si la
     * línea de destino lo permite.
     *
     * @param delta desplazamiento relativo en filas
     */
    void moveRows(int delta) {
        row = Math.clamp((long) row + delta, 0, lines.size() - 1);
        StringBuilder line = current();
        column = Math.min(column, line.length());
        // Si la posición cae dentro de un par sustituto, retrocede a su inicio.
        if (column > 0 && column < line.length() && Character.isLowSurrogate(line.charAt(column))
                && Character.isHighSurrogate(line.charAt(column - 1))) {
            column--;
        }
    }

    /** Sitúa el cursor al comienzo de la línea. */
    void home() {
        column = 0;
    }

    /** Sitúa el cursor al final de la línea. */
    void end() {
        column = current().length();
    }
}
