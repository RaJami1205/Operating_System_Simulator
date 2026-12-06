/*
 * Ejercita el buffer y los modos de note con entradas de terminal controladas. Comprueba guardado,
 * descarte y presupuesto UTF-8.
 */
package io.github.rajami1205.filesystem.presentation;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import org.jline.terminal.Size;
import org.jline.terminal.Terminal;
import org.jline.terminal.impl.DumbTerminal;
import org.jline.terminal.impl.ExternalTerminal;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EditorTest {
    private static final String CTRL_X = "\u0018";

    /** Verifica edición por líneas preservando code points completos. */
    @Test void bufferEditsLinesAndKeepsCodePointsWhole() {
        var buffer = new TextBuffer("hola\n😀b\n");
        assertEquals(3, buffer.lineCount());
        assertEquals("hola\n😀b\n", buffer.text());
        buffer.end();
        buffer.insert(" mundo\nx");
        assertEquals("hola mundo\nx\n😀b\n", buffer.text());
        buffer.moveRows(1);
        assertEquals(0, buffer.column(), "column 1 would split the emoji");
        buffer.right();
        assertEquals(2, buffer.column());
        buffer.backspace();
        assertEquals("b", buffer.line(2));
        buffer.backspace();
        assertEquals("xb", buffer.line(1));
        buffer.end();
        buffer.delete();
        assertEquals("hola mundo\nxb", buffer.text());
        buffer.home();
        buffer.left();
        assertEquals(0, buffer.row());
        assertEquals(10, buffer.column());
        buffer.newline();
        assertEquals("hola mundo\n\nxb", buffer.text());
        buffer.moveRows(-5);
        assertEquals(0, buffer.row());
        assertEquals(0, buffer.column());
        var emoji = new TextBuffer("a😀");
        emoji.end();
        emoji.moveRows(0);
        emoji.left();
        assertEquals(1, emoji.column());
        assertEquals("", new TextBuffer("").text());
    }

    // Terminal Java en todos los sistemas. En Linux, el pty real de TerminalBuilder se cerraría antes de leer las teclas.
    /**
     * Prepara el terminal de pantalla para la prueba.
     *
     * @param keys asociaciones de teclas
     * @param output destino de la salida del proceso
     * @return terminal controlado para la prueba
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    private static Terminal screen(String keys, ByteArrayOutputStream output) throws Exception {
        var input = new ByteArrayInputStream(keys.getBytes(StandardCharsets.UTF_8));
        var terminal = new ExternalTerminal("editor", "xterm-256color", input, output, StandardCharsets.UTF_8);
        terminal.setSize(new Size(40, 10));
        return terminal;
    }

    /**
     * Ejecuta el editor con la entrada del escenario.
     *
     * @param original contenido inicial
     * @param keys asociaciones de teclas
     * @param saved contenidos guardados por el editor
     * @return resultado del intercambio
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    private static Editor.Result edit(String original, String keys, List<String> saved) throws Exception {
        try (var terminal = screen(keys, new ByteArrayOutputStream())) {
            Editor.Store store = bytes -> saved.add(new String(bytes, StandardCharsets.UTF_8));
            return new Editor(terminal, "t", original, store, prompt -> "").run();
        }
    }

    /**
     * Comprueba edición por teclas y guardado del buffer completo.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void fullScreenKeysEditAndSaveTheWholeBuffer() throws Exception {
        var saved = new ArrayList<String>();
        String keys = "\033[F" + " mundo" + "\033[B" + "fin é😀" + "\177" + "\003" + "\033[H" + "\033[3~" + "\t"
                + CTRL_X + "s";
        assertEquals(Editor.Result.SAVED, edit("hola\n", keys, saved));
        assertEquals(List.of("hola mundo\n    in é"), saved);
    }

    /**
     * Verifica que salir sin cambios o descartarlos evita guardar.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void exitWithoutChangesOrDiscardingNeverSaves() throws Exception {
        var saved = new ArrayList<String>();
        assertEquals(Editor.Result.UNCHANGED, edit("x", CTRL_X, saved));
        assertEquals(Editor.Result.UNCHANGED, edit("x", "y\177" + CTRL_X, saved));
        assertEquals(Editor.Result.DISCARDED, edit("x", "y" + CTRL_X + "n", saved));
        assertEquals(List.of(), saved);
    }

    /**
     * Comprueba continuidad tras Escape y conservación del buffer ante exceso.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void escapeKeepsEditingAndAnOversizedSaveKeepsTheBuffer() throws Exception {
        var saved = new ArrayList<String>();
        assertEquals(Editor.Result.SAVED, edit("", "a" + CTRL_X + "\033" + "b" + CTRL_X + "s", saved));
        assertEquals(List.of("ab"), saved);
        saved.clear();
        String full = "a".repeat(Editor.MAX_BYTES);
        // Se rechaza la inserción antes de modificar el cursor o el buffer.
        String keys = "\033[F" + "b" + CTRL_X + "s" + CTRL_X + "n";
        assertEquals(Editor.Result.UNCHANGED, edit(full, keys, saved));
        assertEquals(List.of(), saved);
    }

    /**
     * Verifica el límite UTF-8 exacto en ambos modos.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void exactUtf8BudgetInBothModes() throws Exception {
        String prefix="a".repeat(Editor.MAX_BYTES-4);
        var buffer=new TextBuffer(prefix);
        buffer.end();
        assertTrue(buffer.insert("😀"));
        int cursor=buffer.column();
        assertFalse(buffer.insert("é"));
        assertFalse(buffer.newline());
        assertEquals(cursor,buffer.column());
        assertEquals(prefix+"😀",buffer.text());
        buffer.backspace();
        assertTrue(buffer.insert("é"));
        assertTrue(buffer.newline());
        String exact=prefix+"日";
        var answers=new ArrayDeque<>(List.of(exact,"extra",":x","s"));
        var saved=new ArrayList<String>();
        try(var terminal=new DumbTerminal(new ByteArrayInputStream(new byte[0]),new ByteArrayOutputStream())) {
            new Editor(terminal,"t","",bytes->saved.add(new String(bytes,StandardCharsets.UTF_8)),p->answers.pop()).run();
        }
        assertEquals(List.of(exact+"\n"),saved);
    }

    /**
     * Comprueba el reemplazo por líneas en el modo de texto.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void lineModeReplacesTheContentWithTypedLines() throws Exception {
        var saved = new ArrayList<String>();
        var answers = new ArrayDeque<>(List.of("uno", "dos", ":x", "", "tres", ":x", "s"));
        var output = new ByteArrayOutputStream();
        try (var terminal = new DumbTerminal(new ByteArrayInputStream(new byte[0]), output)) {
            Editor.Store store = bytes -> saved.add(new String(bytes, StandardCharsets.UTF_8));
            assertEquals(Editor.Result.SAVED, new Editor(terminal, "t", "viejo", store, prompt -> answers.pop()).run());
        }
        assertEquals(List.of("uno\ndos\ntres\n"), saved);
        assertTrue(output.toString(StandardCharsets.UTF_8).startsWith("viejo"));
        var same = new ArrayDeque<>(List.of("igual", ":x"));
        try (var terminal = new DumbTerminal(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream())) {
            Editor.Store store = bytes -> fail("unchanged content is not saved");
            assertEquals(Editor.Result.UNCHANGED, new Editor(terminal, "t", "igual\n", store, prompt -> same.pop()).run());
        }
    }
}
