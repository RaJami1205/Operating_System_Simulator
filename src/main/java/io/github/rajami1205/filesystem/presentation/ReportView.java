package io.github.rajami1205.filesystem.presentation;

import io.github.rajami1205.filesystem.application.Report;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.jline.terminal.Terminal;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStringBuilder;
import org.jline.utils.AttributedStyle;

/**
 * Renders an infoFS, viewFCB or inspectFS report after the Runtime returned it, so no lock is held.
 * Tables shrink to the terminal width; below 80 columns hex rows and map rows are halved.
 */
final class ReportView {
    private static final int DEFAULT_WIDTH = 80;
    private static final int COMPACT_LIMIT = 80;
    private static final int MINIMUM_COLUMN = 6;
    private static final String GAP = "  ";
    private static final String BAR_LETTERS = "MIDFL.";
    private static final String[] BAR_NAMES = {"reservados", "índices", "directorios", "archivos", "links", "libres"};

    private static final AttributedStyle TITLE = AttributedStyle.BOLD.foreground(AttributedStyle.CYAN);
    private static final AttributedStyle HEADER = AttributedStyle.DEFAULT.foreground(AttributedStyle.CYAN);
    private static final AttributedStyle SECONDARY = AttributedStyle.DEFAULT.foreground(AttributedStyle.BRIGHT);
    private static final AttributedStyle WARNING = AttributedStyle.DEFAULT.foreground(AttributedStyle.YELLOW);

    private final Terminal terminal;
    private final int width;

    private ReportView(Terminal terminal) {
        this.terminal = terminal;
        int terminalWidth = terminal.getWidth();
        if (terminalWidth <= 0) {
            terminalWidth = DEFAULT_WIDTH;
        }
        this.width = terminalWidth;
    }

    static void render(Terminal terminal, Report report) {
        var view = new ReportView(terminal);
        for (Report.Section section : report.sections()) {
            view.section(section);
        }
        if (report.truncated()) {
            view.line(new AttributedString("Aviso: resultado truncado al límite de la respuesta", WARNING));
        }
        terminal.flush();
    }

    private void section(Report.Section section) {
        line(new AttributedString(Shell.sanitize(section.title()), TITLE));
        if (!section.columns().isEmpty()) {
            table(section.columns(), section.rows());
        }
        switch (section.kind()) {
            case HEX -> hex(section.base(), section.data());
            case MAP -> map(section.base(), section.data());
            case BAR -> bar(section.data());
            case NONE -> { }
        }
        line(new AttributedString(""));
    }

    // ---- Table ---------------------------------------------------------------------------

    private void table(List<String> columns, List<List<String>> rows) {
        List<String> header = sanitized(columns);
        var body = new ArrayList<List<String>>();
        for (List<String> row : rows) {
            body.add(sanitized(row));
        }
        int[] widths = new int[header.size()];
        measure(widths, header);
        for (List<String> row : body) {
            measure(widths, row);
        }
        fitToWidth(widths);
        line(new AttributedString(formatRow(header, widths), HEADER));
        if (body.isEmpty()) {
            line(new AttributedString("(sin elementos)", SECONDARY));
        }
        for (List<String> row : body) {
            line(new AttributedString(formatRow(row, widths)));
        }
    }

    private static List<String> sanitized(List<String> cells) {
        var result = new ArrayList<String>();
        for (String cell : cells) {
            result.add(Shell.sanitize(cell));
        }
        return result;
    }

    private static void measure(int[] widths, List<String> cells) {
        for (int i = 0; i < cells.size(); i++) {
            int cellWidth = displayWidth(cells.get(i));
            widths[i] = Math.max(widths[i], cellWidth);
        }
    }

    /** Narrows the widest column one step at a time until the row fits or every column is minimal. */
    private void fitToWidth(int[] widths) {
        while (rowWidth(widths) > width) {
            int widest = 0;
            for (int i = 1; i < widths.length; i++) {
                if (widths[i] > widths[widest]) {
                    widest = i;
                }
            }
            if (widths[widest] <= MINIMUM_COLUMN) {
                return;
            }
            widths[widest]--;
        }
    }

    private static int rowWidth(int[] widths) {
        int total = 0;
        for (int columnWidth : widths) {
            total += columnWidth;
        }
        int gaps = GAP.length() * (widths.length - 1);
        return total + gaps;
    }

    private static String formatRow(List<String> cells, int[] widths) {
        var row = new StringBuilder();
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                row.append(GAP);
            }
            String cell = fit(cells.get(i), widths[i]);
            boolean lastColumn = i == cells.size() - 1;
            row.append(cell);
            if (!lastColumn) {
                int padding = widths[i] - displayWidth(cell);
                row.append(" ".repeat(padding));
            }
        }
        return row.toString();
    }

    /** Cuts a cell to its column, marking the cut with "~". */
    private static String fit(String cell, int columnWidth) {
        if (displayWidth(cell) <= columnWidth) {
            return cell;
        }
        var text = new AttributedString(cell);
        String kept = text.columnSubSequence(0, columnWidth - 1).toString();
        return kept + "~";
    }

    private static int displayWidth(String text) {
        return new AttributedString(text).columnLength();
    }

    // ---- Hex dump ------------------------------------------------------------------------

    private void hex(long base, byte[] data) {
        int bytesPerRow = 16;
        if (width < COMPACT_LIMIT) {
            bytesPerRow = 8;
        }
        for (int start = 0; start < data.length; start += bytesPerRow) {
            int end = Math.min(data.length, start + bytesPerRow);
            var hexText = new StringBuilder();
            var asciiText = new StringBuilder();
            for (int i = start; i < end; i++) {
                int value = Byte.toUnsignedInt(data[i]);
                hexText.append(String.format("%02x ", value));
                boolean printable = value >= 0x20 && value < 0x7f;
                if (printable) {
                    asciiText.append((char) value);
                } else {
                    asciiText.append('.');
                }
            }
            String hexColumn = String.format("%-" + (bytesPerRow * 3) + "s", hexText);
            var builder = new AttributedStringBuilder();
            builder.style(SECONDARY).append(String.format("%08x  ", base + start));
            builder.style(AttributedStyle.DEFAULT).append(hexColumn).append(" ");
            builder.style(SECONDARY).append(asciiText.toString());
            line(builder.toAttributedString());
        }
    }

    // ---- Block map and usage bar ---------------------------------------------------------

    private void map(long base, byte[] letters) {
        int blocksPerRow = 64;
        if (width < COMPACT_LIMIT) {
            blocksPerRow = 32;
        }
        for (int start = 0; start < letters.length; start += blocksPerRow) {
            int end = Math.min(letters.length, start + blocksPerRow);
            var builder = new AttributedStringBuilder();
            builder.style(SECONDARY).append(String.format("%8d ", base + start));
            for (int i = start; i < end; i++) {
                char letter = (char) letters[i];
                builder.style(letterStyle(letter)).append(String.valueOf(letter));
            }
            line(builder.toAttributedString());
        }
    }

    private void bar(byte[] data) {
        var counts = ByteBuffer.wrap(data);
        long[] blocks = new long[BAR_LETTERS.length()];
        long total = 0;
        for (int i = 0; i < blocks.length; i++) {
            blocks[i] = Integer.toUnsignedLong(counts.getInt());
            total += blocks[i];
        }
        if (total == 0) {
            return;
        }
        int barWidth = Math.min(50, Math.max(10, width - 10));
        var builder = new AttributedStringBuilder();
        builder.append("[");
        long before = 0;
        for (int i = 0; i < blocks.length; i++) {
            // Rounding the running total keeps the bar exactly barWidth characters long.
            long startColumn = Math.round((double) before * barWidth / total);
            before += blocks[i];
            long endColumn = Math.round((double) before * barWidth / total);
            char letter = BAR_LETTERS.charAt(i);
            String segment = String.valueOf(letter).repeat((int) (endColumn - startColumn));
            builder.style(letterStyle(letter)).append(segment);
        }
        builder.style(AttributedStyle.DEFAULT).append("]");
        line(builder.toAttributedString());
        legend();
    }

    /** "M reservados  I índices ..." wrapped to the terminal width. */
    private void legend() {
        var legend = new AttributedStringBuilder();
        for (int i = 0; i < BAR_LETTERS.length(); i++) {
            char letter = BAR_LETTERS.charAt(i);
            String item = letter + " " + BAR_NAMES[i];
            int separatorLength = legend.length() == 0 ? 0 : GAP.length();
            if (legend.length() + separatorLength + item.length() > width) {
                line(legend.toAttributedString());
                legend = new AttributedStringBuilder();
                separatorLength = 0;
            }
            legend.style(AttributedStyle.DEFAULT).append(GAP.substring(0, separatorLength));
            legend.style(letterStyle(letter)).append(String.valueOf(letter));
            legend.style(AttributedStyle.DEFAULT).append(" " + BAR_NAMES[i]);
        }
        line(legend.toAttributedString());
    }

    /** Violet metadata and links, amber indices, blue directories, teal file data, gray free. */
    private static AttributedStyle letterStyle(char letter) {
        int color = switch (letter) {
            case 'M' -> AttributedStyle.MAGENTA;
            case 'I' -> AttributedStyle.YELLOW;
            case 'D' -> AttributedStyle.BLUE;
            case 'F' -> AttributedStyle.CYAN;
            case 'L' -> AttributedStyle.MAGENTA + AttributedStyle.BRIGHT;
            case '.' -> AttributedStyle.BRIGHT;
            default -> AttributedStyle.RED;
        };
        return AttributedStyle.DEFAULT.foreground(color);
    }

    private void line(AttributedString text) {
        terminal.writer().println(text.toAnsi(terminal));
    }
}
