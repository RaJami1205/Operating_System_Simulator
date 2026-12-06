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

    // A pure-Java terminal on every OS: TerminalBuilder opens a real pty on Linux, which closes before the keys are read.
    private static Terminal screen(String keys, ByteArrayOutputStream output) throws Exception {
        var input = new ByteArrayInputStream(keys.getBytes(StandardCharsets.UTF_8));
        var terminal = new ExternalTerminal("editor", "xterm-256color", input, output, StandardCharsets.UTF_8);
        terminal.setSize(new Size(40, 10));
        return terminal;
    }

    private static Editor.Result edit(String original, String keys, List<String> saved) throws Exception {
        try (var terminal = screen(keys, new ByteArrayOutputStream())) {
            Editor.Store store = bytes -> saved.add(new String(bytes, StandardCharsets.UTF_8));
            return new Editor(terminal, "t", original, store, prompt -> "").run();
        }
    }

    @Test void fullScreenKeysEditAndSaveTheWholeBuffer() throws Exception {
        var saved = new ArrayList<String>();
        String keys = "\033[F" + " mundo" + "\033[B" + "fin é😀" + "\177" + "\003" + "\033[H" + "\033[3~" + "\t"
                + CTRL_X + "s";
        assertEquals(Editor.Result.SAVED, edit("hola\n", keys, saved));
        assertEquals(List.of("hola mundo\n    in é"), saved);
    }

    @Test void exitWithoutChangesOrDiscardingNeverSaves() throws Exception {
        var saved = new ArrayList<String>();
        assertEquals(Editor.Result.UNCHANGED, edit("x", CTRL_X, saved));
        assertEquals(Editor.Result.UNCHANGED, edit("x", "y\177" + CTRL_X, saved));
        assertEquals(Editor.Result.DISCARDED, edit("x", "y" + CTRL_X + "n", saved));
        assertEquals(List.of(), saved);
    }

    @Test void escapeKeepsEditingAndAnOversizedSaveKeepsTheBuffer() throws Exception {
        var saved = new ArrayList<String>();
        assertEquals(Editor.Result.SAVED, edit("", "a" + CTRL_X + "\033" + "b" + CTRL_X + "s", saved));
        assertEquals(List.of("ab"), saved);
        saved.clear();
        String full = "a".repeat(Editor.MAX_BYTES);
        // Insertion is refused before the cursor or buffer changes.
        String keys = "\033[F" + "b" + CTRL_X + "s" + CTRL_X + "n";
        assertEquals(Editor.Result.UNCHANGED, edit(full, keys, saved));
        assertEquals(List.of(), saved);
    }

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
