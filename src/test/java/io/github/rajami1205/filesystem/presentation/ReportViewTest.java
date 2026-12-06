package io.github.rajami1205.filesystem.presentation;

import io.github.rajami1205.filesystem.application.Report;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.jline.terminal.Size;
import org.jline.terminal.Terminal;
import org.jline.terminal.impl.DumbTerminal;
import org.jline.terminal.impl.ExternalTerminal;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ReportViewTest {
    private static final String ANSI = "\u001b\\[[0-9;]*m";

    private static Report sample() {
        var rows = List.of(
                List.of("Nombre", "volumen\u001b[31m"),
                List.of("Ruta", "/user/alice/" + "x".repeat(150)));
        var table = new Report.Section("Volumen", List.of("Campo", "Valor"), rows, Report.Kind.NONE, 0, new byte[0]);
        byte[] bytes = new byte[32];
        bytes[0] = 'O';
        var hex = new Report.Section("Bytes", List.of(), List.of(), Report.Kind.HEX, 0, bytes);
        byte[] letters = "MIDFL.".repeat(20).getBytes(StandardCharsets.US_ASCII);
        var map = new Report.Section("Bitmap", List.of(), List.of(), Report.Kind.MAP, 100, letters);
        var counts = ByteBuffer.allocate(24).putInt(10).putInt(2).putInt(3).putInt(5).putInt(1).putInt(79).array();
        var bar = new Report.Section("Uso", List.of(), List.of(), Report.Kind.BAR, 0, counts);
        return new Report(List.of(table, hex, map, bar), true);
    }

    private static List<String> render(int width) throws Exception {
        var output = new ByteArrayOutputStream();
        var input = new ByteArrayInputStream(new byte[0]);
        try (Terminal terminal = new ExternalTerminal("report", "xterm-256color", input, output, StandardCharsets.UTF_8)) {
            terminal.setSize(new Size(width, 40));
            ReportView.render(terminal, sample());
        }
        String plain = output.toString(StandardCharsets.UTF_8).replaceAll(ANSI, "").replace("\r", "");
        return plain.lines().toList();
    }

    @Test void tablesFitTheWidthAndDataRowsHalveWhenCompact() throws Exception {
        for (int width : new int[] {120, 100, 60}) {
            List<String> lines = render(width);
            for (String line : lines) {
                assertTrue(line.length() <= width, width + " columns: " + line);
            }
            assertTrue(lines.stream().anyMatch(line -> line.endsWith("~")), "long path is cut");
            assertTrue(lines.stream().anyMatch(line -> line.contains("volumen?[31m")), "control sequence sanitized");
            assertTrue(lines.getLast().contains("truncado"));
        }
        List<String> standard = render(100);
        assertTrue(standard.contains("00000000  4f 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00  O..............."));
        assertTrue(standard.contains("     100 " + "MIDFL.".repeat(20).substring(0, 64)));
        List<String> compact = render(60);
        assertTrue(compact.contains("00000000  4f 00 00 00 00 00 00 00  O......."));
        assertTrue(compact.contains("     100 " + "MIDFL.".repeat(20).substring(0, 32)));
        // 100 blocks: 10 M, 2 I, 3 D, 5 F, 1 L, 79 free, scaled to 50 characters.
        assertTrue(standard.contains("[MMMMMIDDFFL" + ".".repeat(39) + "]"), String.join("\n", standard));
    }

    @Test void aDumbTerminalGetsNoEscapeSequences() throws Exception {
        var output = new ByteArrayOutputStream();
        try (var terminal = new DumbTerminal(new ByteArrayInputStream(new byte[0]), output)) {
            ReportView.render(terminal, sample());
        }
        String text = output.toString(StandardCharsets.UTF_8);
        assertFalse(text.contains("\u001b"));
        assertTrue(text.contains("Volumen"));
    }
}
