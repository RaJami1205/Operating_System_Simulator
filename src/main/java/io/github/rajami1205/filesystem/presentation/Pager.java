package io.github.rajami1205.filesystem.presentation;

import io.github.rajami1205.filesystem.application.RuntimeClient;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import org.jline.keymap.BindingReader;
import org.jline.keymap.KeyMap;
import org.jline.terminal.Attributes;
import org.jline.terminal.Terminal;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStyle;
import org.jline.utils.InfoCmp.Capability;

/**
 * Full-screen reader for less. Content is fetched in 64 KiB ranges only when the view needs it, and the
 * Runtime re-authorizes every range. A refused read keeps what was already shown and allows only q.
 */
final class Pager {
    @FunctionalInterface
    interface Source { byte[] read(long offset, int length) throws IOException; }

    @FunctionalInterface
    interface LineInput { String ask(String prompt); }

    private enum Key { UP, DOWN, PAGE_UP, PAGE_DOWN, HOME, END, QUIT, NONE }

    private static final int TAB_WIDTH = 4;
    private static final int DUMB_PAGE = 23;
    private static final int DUMB_WIDTH = 80;

    private final Terminal terminal;
    private final String title;
    private final Source source;
    private final LineInput input;
    private final Utf8Stream decoder = new Utf8Stream();
    private final List<String> lines = new ArrayList<>();
    private final StringBuilder partialLine = new StringBuilder();
    private final List<String> rows = new ArrayList<>();
    private int rowsWidth = -1;
    private int wrappedLines;
    private long offset;
    private boolean complete;
    private String notice;

    Pager(Terminal terminal, String title, Source source, LineInput input) {
        this.terminal = terminal;
        this.title = title;
        this.source = source;
        this.input = input;
    }

    void run() throws IOException {
        if (terminal.getType().startsWith(Terminal.TYPE_DUMB)) {
            runLineMode();
        } else {
            runFullScreen();
        }
    }

    // ---- Content -------------------------------------------------------------------------

    /** Fetches one more range. Returns false once the file is complete or a read was refused. */
    private boolean loadMore() throws IOException {
        if (complete) {
            return false;
        }
        byte[] chunk;
        try {
            chunk = source.read(offset, Shell.READ_CHUNK);
        } catch (RuntimeClient.Failure refused) {
            complete = true;
            notice = Shell.failureMessage(refused) + ": no se leerán más datos";
            return false;
        }
        offset += chunk.length;
        boolean last = chunk.length < Shell.READ_CHUNK;
        String text = decoder.decode(chunk, last);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                finishLine();
            } else {
                partialLine.append(c);
            }
        }
        if (last) {
            complete = true;
            if (!partialLine.isEmpty()) {
                finishLine();
            }
        }
        return true;
    }

    private void finishLine() {
        String clean = Shell.sanitizeText(partialLine.toString()).replace("\t", " ".repeat(TAB_WIDTH));
        lines.add(clean);
        partialLine.setLength(0);
    }

    /** Splits loaded lines into screen rows; a width change rebuilds them. */
    private void wrap(int width) {
        if (width != rowsWidth) {
            rows.clear();
            wrappedLines = 0;
            rowsWidth = width;
        }
        for (; wrappedLines < lines.size(); wrappedLines++) {
            String line = lines.get(wrappedLines);
            if (line.isEmpty()) {
                rows.add("");
                continue;
            }
            for (AttributedString part : new AttributedString(line).columnSplitLength(width)) {
                rows.add(part.toString());
            }
        }
    }

    private void ensureRows(int needed, int width) throws IOException {
        wrap(width);
        while (rows.size() < needed && loadMore()) {
            wrap(width);
        }
    }

    // ---- Full screen ---------------------------------------------------------------------

    private void runFullScreen() throws IOException {
        Attributes saved = terminal.enterRawMode();
        terminal.puts(Capability.enter_ca_mode);
        terminal.puts(Capability.keypad_xmit);
        terminal.puts(Capability.cursor_invisible);
        try {
            KeyMap<Key> keys = keyMap();
            BindingReader reader = new BindingReader(terminal.reader());
            int top = 0;
            while (true) {
                // shortcut: a resize is applied on the next key press; add a WINCH handler if it must be instant.
                int width = Math.max(1, terminal.getWidth());
                int page = Math.max(1, terminal.getHeight() - 1);
                ensureRows(top + page, width);
                top = Math.max(0, Math.min(top, rows.size() - page));
                render(top, page, width);
                Key key = reader.readBinding(keys);
                if (key == null || key == Key.QUIT) {
                    return;
                }
                switch (key) {
                    case UP -> top -= 1;
                    case DOWN -> top += 1;
                    case PAGE_UP -> top -= page;
                    case PAGE_DOWN -> top += page;
                    case HOME -> top = 0;
                    case END -> {
                        ensureRows(Integer.MAX_VALUE, width);
                        top = rows.size();
                    }
                    default -> { }
                }
                top = Math.max(0, top);
            }
        } finally {
            terminal.puts(Capability.cursor_normal);
            terminal.puts(Capability.keypad_local);
            terminal.puts(Capability.exit_ca_mode);
            terminal.setAttributes(saved);
            terminal.flush();
        }
    }

    private void render(int top, int page, int width) {
        PrintWriter out = terminal.writer();
        terminal.puts(Capability.clear_screen);
        for (int i = 0; i < page; i++) {
            int row = top + i;
            if (row < rows.size()) {
                out.print(rows.get(row));
            } else if (row == 0) {
                out.print("(archivo vacío)");
            } else {
                out.print("~");
            }
            // Raw mode may disable output post-processing, so return the carriage explicitly.
            out.print("\r\n");
        }
        String range = rows.isEmpty() ? "0" : (top + 1) + "-" + Math.min(top + page, rows.size());
        String total = rows.size() + (complete ? "" : "+");
        String status = title + "  filas " + range + " de " + total + "  ↑↓ PgUp PgDn Home End  q salir";
        if (notice != null) {
            status = notice + "  (q salir)";
        }
        var styled = new AttributedString(status, AttributedStyle.INVERSE);
        out.print(styled.columnSubSequence(0, Math.max(1, width - 1)).toAnsi(terminal));
        terminal.flush();
    }

    private KeyMap<Key> keyMap() {
        var keys = new KeyMap<Key>();
        bind(keys, Key.UP, Capability.key_up, "\033[A", "\033OA");
        bind(keys, Key.DOWN, Capability.key_down, "\033[B", "\033OB");
        bind(keys, Key.PAGE_UP, Capability.key_ppage, "\033[5~");
        bind(keys, Key.PAGE_DOWN, Capability.key_npage, "\033[6~");
        bind(keys, Key.HOME, Capability.key_home, "\033[H", "\033OH", "\033[1~");
        bind(keys, Key.END, Capability.key_end, "\033[F", "\033OF", "\033[4~");
        keys.bind(Key.QUIT, "q", "Q", KeyMap.ctrl('C'));
        keys.setNomatch(Key.NONE);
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

    private void runLineMode() throws IOException {
        int page = terminal.getHeight() > 1 ? terminal.getHeight() - 1 : DUMB_PAGE;
        int width = terminal.getWidth() > 0 ? terminal.getWidth() : DUMB_WIDTH;
        PrintWriter out = terminal.writer();
        int shown = 0;
        while (true) {
            ensureRows(shown + page, width);
            int end = Math.min(shown + page, rows.size());
            for (int row = shown; row < end; row++) {
                out.println(rows.get(row));
            }
            shown = end;
            if (complete && shown >= rows.size()) {
                if (notice != null) {
                    out.println(notice);
                } else if (rows.isEmpty()) {
                    out.println("(archivo vacío)");
                } else {
                    out.println("(fin de " + title + ")");
                }
                terminal.flush();
                while (!input.ask("q + Enter para salir: ").strip().equalsIgnoreCase("q")) {
                    // The READ handle stays bound until quit or client EOF.
                }
                return;
            }
            terminal.flush();
            String answer = input.ask("-- más: Enter sigue, q + Enter sale -- ");
            if (answer.strip().equalsIgnoreCase("q")) {
                return;
            }
        }
    }
}
