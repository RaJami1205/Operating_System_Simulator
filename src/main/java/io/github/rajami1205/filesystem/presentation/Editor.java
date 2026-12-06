package io.github.rajami1205.filesystem.presentation;

import io.github.rajami1205.filesystem.application.RuntimeClient;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import org.jline.keymap.BindingReader;
import org.jline.keymap.KeyMap;
import org.jline.reader.EndOfFileException;
import org.jline.terminal.Attributes;
import org.jline.terminal.Terminal;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStyle;
import org.jline.utils.InfoCmp.Capability;

/**
 * The note editor. The text lives only in this client's memory until Ctrl+X → S sends it whole; the
 * Runtime then replaces the file atomically. A refused save keeps the buffer, so the user can retry,
 * keep editing or discard. A lost response escapes as an IOException: its outcome is unknown.
 */
final class Editor {
    @FunctionalInterface
    interface Store { void save(byte[] content) throws IOException; }

    enum Result { SAVED, DISCARDED, UNCHANGED }

    private enum Key { UP, DOWN, LEFT, RIGHT, HOME, END, PAGE_UP, PAGE_DOWN, BACKSPACE, DELETE, ENTER, TAB,
        EXIT, INTERRUPT, ESCAPE, TEXT }

    /** Same limit the Runtime enforces on SAVE. */
    static final int MAX_BYTES = 1024 * 1024;
    private static final String TAB = "    ";
    private static final String END_OF_INPUT = ":x";

    private final Terminal terminal;
    private final String title;
    private final String original;
    private final Store store;
    private final Pager.LineInput input;
    private final TextBuffer buffer;
    private String notice;

    Editor(Terminal terminal, String title, String original, Store store, Pager.LineInput input) {
        this.terminal = terminal;
        this.title = title;
        this.original = original;
        this.store = store;
        this.input = input;
        this.buffer = new TextBuffer(original);
    }

    Result run() throws IOException {
        if (terminal.getType().startsWith(Terminal.TYPE_DUMB)) {
            return runLineMode();
        }
        return runFullScreen();
    }

    /** Sends the text. Returns false, with a notice, when it was refused and nothing changed. */
    private boolean trySave(String text) throws IOException {
        byte[] content = text.getBytes(StandardCharsets.UTF_8);
        if (content.length > MAX_BYTES) {
            notice = "No se guardó: el texto ocupa " + content.length + " bytes y el máximo es 1 MiB";
            return false;
        }
        try {
            store.save(content);
            return true;
        } catch (RuntimeClient.Failure refused) {
            notice = "No se guardó: " + Shell.failureMessage(refused);
            return false;
        }
    }

    // ---- Full screen ---------------------------------------------------------------------

    private Result runFullScreen() throws IOException {
        Attributes saved = terminal.enterRawMode();
        terminal.puts(Capability.enter_ca_mode);
        terminal.puts(Capability.keypad_xmit);
        try {
            KeyMap<Key> keys = keyMap();
            BindingReader reader = new BindingReader(terminal.reader());
            int top = 0;
            int left = 0;
            boolean asking = false;
            while (true) {
                // shortcut: a resize is applied on the next key press; add a WINCH handler if it must be instant.
                int width = Math.max(1, terminal.getWidth());
                int page = Math.max(1, terminal.getHeight() - 1);
                top = Math.clamp(top, Math.max(0, buffer.row() - page + 1), buffer.row());
                int cursor = displayColumn(buffer.line(buffer.row()), buffer.column());
                left = Math.clamp(left, Math.max(0, cursor - width + 1), cursor);
                render(top, left, page, width, asking);
                Key key = reader.readBinding(keys);
                if (key == null) {
                    // The terminal closed: unsaved edits are discarded and the handle is released.
                    throw new EndOfFileException();
                }
                String typed = reader.getLastBinding();
                if (asking) {
                    if (key == Key.ESCAPE) {
                        asking = false;
                    } else if (key == Key.TEXT && typed.equalsIgnoreCase("n")) {
                        return Result.DISCARDED;
                    } else if (key == Key.TEXT && typed.equalsIgnoreCase("s")) {
                        if (trySave(buffer.text())) {
                            return Result.SAVED;
                        }
                        asking = false;
                    }
                    continue;
                }
                notice = null;
                switch (key) {
                    case EXIT -> {
                        if (buffer.text().equals(original)) {
                            return Result.UNCHANGED;
                        }
                        asking = true;
                    }
                    case INTERRUPT -> notice = "Use Ctrl+X para salir";
                    case UP -> buffer.moveRows(-1);
                    case DOWN -> buffer.moveRows(1);
                    case PAGE_UP -> buffer.moveRows(-page);
                    case PAGE_DOWN -> buffer.moveRows(page);
                    case LEFT -> buffer.left();
                    case RIGHT -> buffer.right();
                    case HOME -> buffer.home();
                    case END -> buffer.end();
                    case BACKSPACE -> buffer.backspace();
                    case DELETE -> buffer.delete();
                    case ENTER -> { if (!buffer.newline()) notice = "Límite de 1 MiB"; }
                    case TAB -> { if (!buffer.insert(TAB)) notice = "Límite de 1 MiB"; }
                    case TEXT -> {
                        // Unknown escape sequences and other control keys are ignored, never inserted.
                        if (typed.chars().noneMatch(Character::isISOControl)) {
                            if (!buffer.insert(typed)) notice = "Límite de 1 MiB";
                        }
                    }
                    default -> { }
                }
            }
        } finally {
            terminal.puts(Capability.keypad_local);
            terminal.puts(Capability.exit_ca_mode);
            terminal.setAttributes(saved);
            terminal.flush();
        }
    }

    /** Screen columns before the cursor; control characters are shown as one '?' each. */
    private static int displayColumn(String line, int column) {
        return new AttributedString(Shell.sanitize(line.substring(0, column))).columnLength();
    }

    private void render(int top, int left, int page, int width, boolean asking) {
        PrintWriter out = terminal.writer();
        terminal.puts(Capability.clear_screen);
        for (int i = 0; i < page; i++) {
            int row = top + i;
            if (row < buffer.lineCount()) {
                var line = new AttributedString(Shell.sanitize(buffer.line(row)));
                out.print(line.columnSubSequence(left, left + width).toString());
            } else {
                out.print("~");
            }
            // Raw mode may disable output post-processing, so return the carriage explicitly.
            out.print("\r\n");
        }
        String changed = buffer.text().equals(original) ? "" : " [modificado]";
        String status = title + changed + "  línea " + (buffer.row() + 1) + ", col " + (buffer.column() + 1)
                + "  Ctrl+X salir";
        if (asking) {
            status = "¿Guardar cambios en " + title + "?  S guardar · N descartar · Esc seguir editando";
        } else if (notice != null) {
            status = notice + "  (Ctrl+X salir)";
        }
        var styled = new AttributedString(status, AttributedStyle.INVERSE);
        out.print(styled.columnSubSequence(0, Math.max(1, width - 1)).toAnsi(terminal));
        int cursor = displayColumn(buffer.line(buffer.row()), buffer.column());
        terminal.puts(Capability.cursor_address, buffer.row() - top, cursor - left);
        terminal.flush();
    }

    private KeyMap<Key> keyMap() {
        var keys = new KeyMap<Key>();
        bind(keys, Key.UP, Capability.key_up, "\033[A", "\033OA");
        bind(keys, Key.DOWN, Capability.key_down, "\033[B", "\033OB");
        bind(keys, Key.RIGHT, Capability.key_right, "\033[C", "\033OC");
        bind(keys, Key.LEFT, Capability.key_left, "\033[D", "\033OD");
        bind(keys, Key.PAGE_UP, Capability.key_ppage, "\033[5~");
        bind(keys, Key.PAGE_DOWN, Capability.key_npage, "\033[6~");
        bind(keys, Key.HOME, Capability.key_home, "\033[H", "\033OH", "\033[1~");
        bind(keys, Key.END, Capability.key_end, "\033[F", "\033OF", "\033[4~");
        bind(keys, Key.DELETE, Capability.key_dc, "\033[3~");
        keys.bind(Key.BACKSPACE, "\177", KeyMap.ctrl('H'));
        keys.bind(Key.ENTER, "\r", "\n");
        keys.bind(Key.TAB, "\t");
        keys.bind(Key.EXIT, KeyMap.ctrl('X'));
        keys.bind(Key.INTERRUPT, KeyMap.ctrl('C'));
        keys.bind(Key.ESCAPE, KeyMap.esc());
        // Anything without a binding (letters, accents, emoji, unknown sequences) arrives as TEXT.
        keys.setNomatch(Key.TEXT);
        keys.setUnicode(Key.TEXT);
        keys.setAmbiguousTimeout(100);
        return keys;
    }

    /** Binds the terminal's own sequence for the key plus the common ANSI ones. */
    private void bind(KeyMap<Key> keys, Key key, Capability capability, String... sequences) {
        String fromTerminal = KeyMap.key(terminal, capability);
        if (fromTerminal != null && !fromTerminal.isEmpty()) {
            keys.bind(key, fromTerminal);
        }
        keys.bind(key, sequences);
    }

    // ---- Line mode (IDE console, redirected input) ---------------------------------------

    /** Without a real terminal there are no keys: the typed lines replace the whole content. */
    private Result runLineMode() throws IOException {
        PrintWriter out = terminal.writer();
        if (original.isEmpty()) {
            out.println("(archivo vacío)");
        } else {
            out.print(Shell.sanitizeText(original));
            if (!original.endsWith("\n")) {
                out.println();
            }
        }
        out.println("Escriba el nuevo contenido; reemplaza todo el archivo. Una línea con solo "
                + END_OF_INPUT + " termina.");
        terminal.flush();
        int bytes = 0;
        var text = new StringBuilder();
        while (true) {
            String line = input.ask("");
            if (!line.equals(END_OF_INPUT)) {
                int length = TextBuffer.utf8Size(line);
                if (length >= MAX_BYTES - bytes) {
                    out.println("Límite de 1 MiB; línea omitida");
                    terminal.flush();
                    continue;
                }
                bytes += length + 1;
                text.append(line).append('\n');
                continue;
            }
            if (text.toString().equals(original)) {
                return Result.UNCHANGED;
            }
            while (true) {
                String answer = input.ask("¿Guardar? S guardar, N descartar, Enter seguir escribiendo: ").strip();
                if (answer.equalsIgnoreCase("n")) {
                    return Result.DISCARDED;
                }
                if (!answer.equalsIgnoreCase("s")) {
                    break;
                }
                if (trySave(text.toString())) {
                    return Result.SAVED;
                }
                out.println(notice);
                terminal.flush();
            }
        }
    }
}
