package io.github.rajami1205.filesystem.presentation;

import java.util.ArrayList;
import java.util.List;

/**
 * The note buffer: lines split on '\n' plus a cursor. The column counts UTF-16 units but always sits
 * on a code point boundary, so an emoji is never cut in half. text() rebuilds exactly what was loaded.
 */
final class TextBuffer {
    private final List<StringBuilder> lines = new ArrayList<>();
    private int bytes;
    private int row;
    private int column;

    TextBuffer(String text) {
        bytes = utf8Size(text);
        if (bytes > Editor.MAX_BYTES) throw new IllegalArgumentException("El texto supera 1 MiB");
        for (String line : text.split("\n", -1)) {
            lines.add(new StringBuilder(line));
        }
    }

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

    int row() {
        return row;
    }

    int column() {
        return column;
    }

    int lineCount() {
        return lines.size();
    }

    String line(int index) {
        return lines.get(index).toString();
    }

    private StringBuilder current() {
        return lines.get(row);
    }

    // ---- Editing ---------------------------------------------------------------------------

    /** Inserts typed text at the cursor; a '\n' splits the line. */
    static int utf8Size(String text) {
        return text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }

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

    boolean newline() { return insert("\n"); }

    private void splitLine() {
        StringBuilder line = current();
        String rest = line.substring(column);
        line.setLength(column);
        row++;
        lines.add(row, new StringBuilder(rest));
        column = 0;
    }

    /** Deletes the code point before the cursor, or joins this line to the previous one. */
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

    /** Deletes the code point at the cursor, or joins the next line to this one. */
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

    // ---- Movement --------------------------------------------------------------------------

    void left() {
        if (column > 0) {
            column = current().offsetByCodePoints(column, -1);
        } else if (row > 0) {
            row--;
            column = current().length();
        }
    }

    void right() {
        if (column < current().length()) {
            column = current().offsetByCodePoints(column, 1);
        } else if (row + 1 < lines.size()) {
            row++;
            column = 0;
        }
    }

    /** Moves by delta lines (negative is up), keeping the column where the new line allows it. */
    void moveRows(int delta) {
        row = Math.clamp((long) row + delta, 0, lines.size() - 1);
        StringBuilder line = current();
        column = Math.min(column, line.length());
        // Landing between the two halves of a surrogate pair moves back to the pair's start.
        if (column > 0 && column < line.length() && Character.isLowSurrogate(line.charAt(column))
                && Character.isHighSurrogate(line.charAt(column - 1))) {
            column--;
        }
    }

    void home() {
        column = 0;
    }

    void end() {
        column = current().length();
    }
}
