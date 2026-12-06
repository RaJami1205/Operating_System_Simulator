/*
 * Implementa note sobre un buffer local y un WRITE handle. Coordina edición en pantalla o por
 * líneas y confirmación de guardado.
 */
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
 * Editor de note. Ctrl+X y S envían el buffer local completo para reemplazo atómico. Un rechazo
 * permite reintentar, editar o descartar. Perder la respuesta deja el resultado desconocido.
 */
final class Editor {
    @FunctionalInterface
    interface Store {
        /**
         * Entrega el contenido editado al destino de guardado.
         *
         * @param content contenido del recurso en bytes
         * @throws IOException si falla la operación de entrada o salida
         */
        void save(byte[] content) throws IOException; }

    enum Result { SAVED, DISCARDED, UNCHANGED }

    private enum Key { UP, DOWN, LEFT, RIGHT, HOME, END, PAGE_UP, PAGE_DOWN, BACKSPACE, DELETE, ENTER, TAB,
        EXIT, INTERRUPT, ESCAPE, TEXT }

    /** Mismo límite que aplica el Runtime a SAVE. */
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

    /**
     * Vincula el terminal y el almacenamiento del documento.
     *
     * @param terminal terminal de la Session
     * @param title título visible
     * @param original contenido inicial
     * @param store destino del guardado
     * @param input entrada que se suministra
     */
    Editor(Terminal terminal, String title, String original, Store store, Pager.LineInput input) {
        this.terminal = terminal;
        this.title = title;
        this.original = original;
        this.store = store;
        this.input = input;
        this.buffer = new TextBuffer(original);
    }

    /**
     * Selecciona el modo de edición apropiado para el terminal.
     *
     * @return resultado del intercambio
     * @throws IOException si falla la operación de entrada o salida
     */
    Result run() throws IOException {
        if (terminal.getType().startsWith(Terminal.TYPE_DUMB)) {
            return runLineMode();
        }
        return runFullScreen();
    }

    /**
     * Intenta guardar el contenido y comunica el resultado al usuario. Un rechazo conserva el
     * documento y devuelve false con un aviso.
     *
     * @param text texto que se procesa
     * @return true si se confirmó el guardado
     * @throws IOException si falla la operación de entrada o salida
     */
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

    // Pantalla completa.

    /**
     * Procesa las teclas de edición y restaura el terminal al salir.
     *
     * @return resultado del intercambio
     * @throws IOException si falla la operación de entrada o salida
     */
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
                // El nuevo tamaño se aplica al recibir la siguiente tecla.
                int width = Math.max(1, terminal.getWidth());
                int page = Math.max(1, terminal.getHeight() - 1);
                top = Math.clamp(top, Math.max(0, buffer.row() - page + 1), buffer.row());
                int cursor = displayColumn(buffer.line(buffer.row()), buffer.column());
                left = Math.clamp(left, Math.max(0, cursor - width + 1), cursor);
                render(top, left, page, width, asking);
                Key key = reader.readBinding(keys);
                if (key == null) {
                    // Cerrar el terminal descarta las ediciones pendientes y permite liberar el handle.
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
                        // Se ignoran secuencias desconocidas y teclas de control sin insertarlas.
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

    /**
     * Calcula la columna visible del cursor. Los controles ocupan una columna visible como signo de
     * interrogación.
     *
     * @param line línea de entrada
     * @param column columna del cursor
     * @return número de columnas visibles antes del cursor
     */
    private static int displayColumn(String line, int column) {
        return new AttributedString(Shell.sanitize(line.substring(0, column))).columnLength();
    }

    /**
     * Dibuja el área visible del documento y el estado.
     *
     * @param top primera fila visible
     * @param left primera columna visible
     * @param page página solicitada
     * @param width anchura del elemento
     * @param asking indica si se espera confirmación
     */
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
            // Raw Mode puede desactivar el procesamiento de salida y exige retorno de carro explícito.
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

    /**
     * Construye las asociaciones de teclas del editor.
     *
     * @return asociaciones de teclas disponibles
     */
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
        // Las secuencias sin asociación llegan como TEXT, incluidos acentos y emoji.
        keys.setNomatch(Key.TEXT);
        keys.setUnicode(Key.TEXT);
        keys.setAmbiguousTimeout(100);
        return keys;
    }

    /**
     * Asocia la acción con las secuencias disponibles. Asocia la secuencia propia del terminal y las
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
     * Recoge líneas completas y permite confirmar el reemplazo. Las líneas introducidas reemplazan el
     * contenido completo.
     *
     * @return resultado del intercambio
     * @throws IOException si falla la operación de entrada o salida
     */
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
