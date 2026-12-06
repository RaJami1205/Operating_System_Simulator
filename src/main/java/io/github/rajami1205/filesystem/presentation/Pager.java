/*
 * Implementa la navegación de less sobre rangos del READ handle. Ajusta filas al terminal y
 * conserva el acceso hasta salir.
 */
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
 * Lector de less. Solicita rangos de 64 KiB bajo demanda y el Runtime reautoriza cada lectura.
 * Un rechazo conserva lo mostrado y permite salir con q.
 */
final class Pager {
    @FunctionalInterface
    interface Source {
        /**
         * Lee un rango de contenido mediante el READ handle.
         *
         * @param offset desplazamiento inicial en bytes
         * @param length longitud solicitada
         * @return bytes del tramo solicitado
         * @throws IOException si falla la operación de entrada o salida
         */
        byte[] read(long offset, int length) throws IOException; }

    @FunctionalInterface
    interface LineInput {
        /**
         * Solicita la acción de navegación.
         *
         * @param prompt indicación de entrada para el usuario
         * @return la acción de navegación
         */
        String ask(String prompt); }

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

    /**
     * Vincula el terminal con la fuente de contenido.
     *
     * @param terminal terminal de la Session
     * @param title título visible
     * @param source origen de la operación
     * @param input entrada que se suministra
     */
    Pager(Terminal terminal, String title, Source source, LineInput input) {
        this.terminal = terminal;
        this.title = title;
        this.source = source;
        this.input = input;
    }

    /**
     * Selecciona la navegación compatible con el terminal.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
    void run() throws IOException {
        if (terminal.getType().startsWith(Terminal.TYPE_DUMB)) {
            runLineMode();
        } else {
            runFullScreen();
        }
    }

    // Contenido.

    /**
     * Carga el siguiente rango sin perder caracteres UTF-8 divididos. Una vez completo el archivo o
     * rechazada la lectura devuelve false.
     *
     * @return indica si se obtuvo otro tramo del archivo
     * @throws IOException si falla la operación de entrada o salida
     */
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

    /** Finaliza la línea lógica acumulada. */
    private void finishLine() {
        String clean = Shell.sanitizeText(partialLine.toString()).replace("\t", " ".repeat(TAB_WIDTH));
        lines.add(clean);
        partialLine.setLength(0);
    }

    /**
     * Ajusta una línea a las columnas disponibles. Al cambiar el ancho se reconstruyen las filas
     * visibles.
     *
     * @param width anchura del elemento
     */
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

    /**
     * Carga contenido hasta disponer de las filas solicitadas.
     *
     * @param needed cantidad de filas necesarias
     * @param width anchura del elemento
     * @throws IOException si falla la operación de entrada o salida
     */
    private void ensureRows(int needed, int width) throws IOException {
        wrap(width);
        while (rows.size() < needed && loadMore()) {
            wrap(width);
        }
    }

    // Pantalla completa.

    /**
     * Procesa navegación y salida explícita en pantalla completa.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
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
                // El nuevo tamaño se aplica al recibir la siguiente tecla.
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

    /**
     * Dibuja la página visible.
     *
     * @param top primera fila visible
     * @param page página solicitada
     * @param width anchura del elemento
     */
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
            // Raw Mode puede desactivar el procesamiento de salida y exige retorno de carro explícito.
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

    /**
     * Construye las asociaciones de teclas del lector.
     *
     * @return asociaciones de teclas disponibles
     */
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

    /**
     * Vincula la acción con las secuencias del terminal. Asocia la secuencia del terminal y las
     * alternativas ANSI habituales.
     *
     * @param keys asociaciones de teclas
     * @param key nombre del campo
     * @param capability capacidad del terminal para la tecla
     * @param sequences secuencias de entrada alternativas
     */
    private void bind(KeyMap<Key> keys, Key key, Capability capability, String... sequences) {
        String fromTerminal = KeyMap.key(terminal, capability);
        if (fromTerminal != null && !fromTerminal.isEmpty()) {
            keys.bind(key, fromTerminal);
        }
        keys.bind(key, sequences);
    }

    // Modo de líneas para consolas o entrada redirigida.

    /**
     * Muestra páginas por líneas y espera la salida del lector.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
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
                    // El READ handle permanece vinculado hasta salir o recibir EOF del cliente.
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
