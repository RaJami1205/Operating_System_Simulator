package io.github.rajami1205.filesystem.presentation;

import io.github.rajami1205.filesystem.application.RuntimeClient;
import io.github.rajami1205.filesystem.model.disk.Fcb;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStyle;
import org.jline.utils.InfoCmp;

/** Interactive command loop. The client only parses and renders; the Runtime validates everything again. */
final class Shell {
    enum Availability { UNMOUNTED, MOUNTED, ALWAYS }

    @FunctionalInterface
    interface Handler { void run(CommandLine.Arguments arguments) throws IOException; }

    record Command(String name, String syntax, String description, Availability availability,
                   int minimumArguments, int maximumArguments, Set<String> valueOptions,
                   Set<String> flagOptions, Handler handler) {}

    private static final int HISTORY_SIZE = 100;
    private static final int LOGIN_ATTEMPTS = 3;

    private final Terminal terminal;
    private final LineReader commandReader;
    private final LineReader promptReader;
    private final List<Command> commands;
    private RuntimeClient client;
    private RuntimeClient.Profile profile;
    private boolean running = true;

    Shell(Terminal terminal) {
        this.terminal = terminal;
        this.commandReader = LineReaderBuilder.builder()
                .terminal(terminal)
                .variable(LineReader.HISTORY_SIZE, HISTORY_SIZE)
                .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
                .build();
        // Wizard answers and credentials never enter the command history.
        this.promptReader = LineReaderBuilder.builder()
                .terminal(terminal)
                .variable(LineReader.DISABLE_HISTORY, true)
                .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
                .build();
        this.commands = List.of(
                new Command("format", "format", "Crea y formatea un disco virtual nuevo",
                        Availability.UNMOUNTED, 0, 0, Set.of(), Set.of(), this::format),
                new Command("help", "help [command]", "Muestra los comandos o la ayuda de uno",
                        Availability.ALWAYS, 0, 1, Set.of(), Set.of(), this::help),
                new Command("clear", "clear", "Limpia la pantalla",
                        Availability.ALWAYS, 0, 0, Set.of(), Set.of(), this::clear),
                new Command("exit", "exit", "Cierra la sesión y sale",
                        Availability.ALWAYS, 0, 0, Set.of(), Set.of(), this::exit),
                new Command("whoami", "whoami", "Muestra el usuario actual",
                        Availability.MOUNTED, 0, 0, Set.of(), Set.of(), this::whoami),
                new Command("pwd", "pwd", "Muestra el directorio actual",
                        Availability.MOUNTED, 0, 0, Set.of(), Set.of(), this::pwd),
                new Command("cd", "cd path", "Cambia el directorio actual",
                        Availability.MOUNTED, 1, 1, Set.of(), Set.of(), this::cd),
                new Command("su", "su [username]", "Cambia de usuario (root por defecto)",
                        Availability.MOUNTED, 0, 1, Set.of(), Set.of(), this::su),
                new Command("passwd", "passwd [username]", "Cambia una contraseña",
                        Availability.MOUNTED, 0, 1, Set.of(), Set.of(), this::passwd),
                new Command("useradd", "useradd username [--group groupname]", "Crea un usuario (solo root)",
                        Availability.MOUNTED, 1, 1, Set.of("--group"), Set.of(), this::useradd),
                new Command("groupadd", "groupadd groupname", "Crea un grupo (solo root)",
                        Availability.MOUNTED, 1, 1, Set.of(), Set.of(), this::groupadd),
                new Command("mkdir", "mkdir path [path ...]", "Crea directorios (todos o ninguno)",
                        Availability.MOUNTED, 1, Integer.MAX_VALUE, Set.of(), Set.of(), this::mkdir),
                new Command("touch", "touch path", "Crea un archivo vacío",
                        Availability.MOUNTED, 1, 1, Set.of(), Set.of(), this::touch),
                new Command("ls", "ls [-R] [path]", "Lista un directorio (-R recursivo)",
                        Availability.MOUNTED, 0, 1, Set.of(), Set.of("-R"), this::ls),
                new Command("rm", "rm [-R] path_or_pattern", "Elimina archivos o directorios (* y ?)",
                        Availability.MOUNTED, 1, 1, Set.of(), Set.of("-R"), this::rm),
                new Command("mv", "mv source destination", "Mueve o renombra sin sobrescribir",
                        Availability.MOUNTED, 2, 2, Set.of(), Set.of(), this::mv),
                new Command("whereis", "whereis filename [search_path]", "Busca un nombre exacto",
                        Availability.MOUNTED, 1, 2, Set.of(), Set.of(), this::whereis),
                new Command("ln", "ln target_path link_path", "Crea un link a un archivo (relativo al link)",
                        Availability.MOUNTED, 2, 2, Set.of(), Set.of(), this::ln),
                new Command("chmod", "chmod mode path", "Cambia permisos: 2 dígitos dueño/grupo (dueño o root)",
                        Availability.MOUNTED, 2, 2, Set.of(), Set.of(), this::chmod),
                new Command("chown", "chown [-R] username path", "Cambia el dueño (solo root)",
                        Availability.MOUNTED, 2, 2, Set.of(), Set.of("-R"), this::chown),
                new Command("chgrp", "chgrp [-R] groupname path", "Cambia el grupo (root o dueño)",
                        Availability.MOUNTED, 2, 2, Set.of(), Set.of("-R"), this::chgrp),
                new Command("cat", "cat path", "Muestra el contenido de un archivo",
                        Availability.MOUNTED, 1, 1, Set.of(), Set.of(), this::cat),
                new Command("less", "less path", "Lee un archivo por páginas (flechas, PgUp/PgDn, Home/End, q)",
                        Availability.MOUNTED, 1, 1, Set.of(), Set.of(), this::less),
                new Command("note", "note path", "Edita un archivo existente (Ctrl+X: S guarda, N descarta, Esc sigue)",
                        Availability.MOUNTED, 1, 1, Set.of(), Set.of(), this::note),
                new Command("viewFilesOpen", "viewFilesOpen", "Muestra los archivos abiertos (detalle solo root)",
                        Availability.MOUNTED, 0, 0, Set.of(), Set.of(), this::viewFilesOpen),
                new Command("infoFS", "infoFS", "Muestra el uso del disco y las tablas",
                        Availability.MOUNTED, 0, 0, Set.of(), Set.of(), this::infoFS),
                new Command("viewFCB", "viewFCB path", "Muestra el FCB, el espacio y la cadena de índices",
                        Availability.MOUNTED, 1, 1, Set.of(), Set.of(), this::viewFCB),
                new Command("inspectFS", "inspectFS view [args]", INSPECT_HELP,
                        Availability.MOUNTED, 1, 3, Set.of(), Set.of(), this::inspectFS));
    }

    // ---- Session start -------------------------------------------------------------------

    /** Authenticates on an already mounted Runtime. Returns false after the allowed attempts. */
    boolean login(RuntimeClient mountedClient) throws IOException {
        for (int attempt = 1; attempt <= LOGIN_ATTEMPTS; attempt++) {
            String username = ask("Usuario: ");
            char[] password = askSecret("Contraseña: ");
            try {
                mountedClient.login(username, password);
                attach(mountedClient);
                return true;
            } catch (RuntimeClient.Failure failure) {
                printError(failureMessage(failure));
            } finally {
                Arrays.fill(password, '\0');
            }
        }
        return false;
    }

    void attach(RuntimeClient mountedClient) throws IOException {
        client = mountedClient;
        refreshProfile();
    }

    // ---- Main loop -----------------------------------------------------------------------

    void run() {
        while (running) {
            String line;
            try {
                line = commandReader.readLine(prompt());
            } catch (UserInterruptException interrupted) {
                continue;
            } catch (EndOfFileException endOfInput) {
                execute("exit");
                break;
            }
            execute(line);
        }
    }

    void execute(String line) {
        try {
            List<String> tokens = CommandLine.tokenize(line);
            if (tokens.isEmpty()) {
                return;
            }
            Command command = find(tokens.getFirst());
            if (command == null) {
                printError("comando desconocido: " + sanitize(tokens.getFirst()) + " (use help)");
                return;
            }
            if (!availableNow(command)) {
                printError(command.name() + " no está disponible " + (client == null ? "sin disco montado" : "con un disco montado"));
                return;
            }
            List<String> rest = tokens.subList(1, tokens.size());
            CommandLine.Arguments arguments = CommandLine.arguments(rest, command.valueOptions(), command.flagOptions());
            int count = arguments.positional().size();
            if (count < command.minimumArguments() || count > command.maximumArguments()) {
                printError("uso: " + command.syntax());
                return;
            }
            command.handler().run(arguments);
            if (running && client != null) {
                refreshProfile();
            }
        } catch (IllegalArgumentException syntax) {
            printError("error de sintaxis: " + syntax.getMessage());
        } catch (RuntimeClient.Failure failure) {
            printError(failureMessage(failure));
        } catch (UserInterruptException | EndOfFileException cancelled) {
            printError("operación cancelada");
        } catch (IOException lost) {
            reportLostConnection(lost);
        }
    }

    private void reportLostConnection(IOException lost) {
        if ("OUTCOME_UNKNOWN".equals(lost.getMessage())) {
            printError("se perdió la respuesta: resultado desconocido, verifique antes de reintentar");
        } else {
            printError("se perdió la conexión con el runtime");
        }
        running = false;
    }

    private Command find(String name) {
        for (Command command : commands) {
            if (command.name().equals(name)) {
                return command;
            }
        }
        return null;
    }

    private boolean availableNow(Command command) {
        boolean mounted = client != null;
        return switch (command.availability()) {
            case ALWAYS -> true;
            case MOUNTED -> mounted;
            case UNMOUNTED -> !mounted;
        };
    }

    private String prompt() {
        if (client == null) {
            return "myFS [unmounted]> ";
        }
        String symbol = profile.uid() == 0 ? "# " : "$ ";
        return sanitize(profile.username()) + "@" + sanitize(profile.volume()) + ":" + sanitize(profile.cwdPath()) + symbol;
    }

    private void refreshProfile() throws IOException {
        profile = client.profile();
    }

    // ---- Commands ------------------------------------------------------------------------

    private void format(CommandLine.Arguments arguments) throws IOException {
        RuntimeClient formatted = new FormatWizard(this).run();
        if (formatted != null) {
            attach(formatted);
            printSuccess("Disco formateado. Sesión iniciada como root.");
        }
    }

    private void help(CommandLine.Arguments arguments) {
        if (arguments.positional().size() == 1) {
            Command command = find(arguments.positional().getFirst());
            if (command == null) {
                printError("comando desconocido: " + sanitize(arguments.positional().getFirst()));
                return;
            }
            print(command.syntax());
            print("  " + command.description());
            return;
        }
        print("Comandos disponibles:");
        for (Command command : commands) {
            if (availableNow(command)) {
                print(String.format("  %-10s %-38s %s", command.name(), command.syntax(), command.description()));
            }
        }
    }

    private void clear(CommandLine.Arguments arguments) {
        terminal.puts(InfoCmp.Capability.clear_screen);
        terminal.flush();
    }

    private void clearHistory() {
        try {
            commandReader.getHistory().purge();
        } catch (IOException neverPersisted) {
            // The history has no file; purge only clears memory.
        }
    }

    private void exit(CommandLine.Arguments arguments) {
        running = false;
        clearHistory();
        if (client == null) {
            return;
        }
        try {
            client.exit();
        } catch (IOException alreadyClosed) {
            // The Runtime releases this session on disconnect as well.
        }
        client = null;
    }

    private void whoami(CommandLine.Arguments arguments) {
        print(sanitize(profile.username()) + " (" + sanitize(profile.fullName()) + ")");
        print("UID " + profile.uid() + "  grupo " + sanitize(profile.group()) + "  HOME " + sanitize(profile.homePath()));
    }

    private void pwd(CommandLine.Arguments arguments) {
        print(sanitize(profile.cwdPath()));
    }

    private void cd(CommandLine.Arguments arguments) throws IOException {
        client.setCwd(arguments.positional().getFirst());
    }

    private void su(CommandLine.Arguments arguments) throws IOException {
        String target = arguments.positional().isEmpty() ? "root" : arguments.positional().getFirst();
        char[] password = askSecret("Contraseña de " + sanitize(target) + ": ");
        try {
            client.switchIdentity(target, password);
        } finally {
            Arrays.fill(password, '\0');
        }
        clearHistory();
    }

    private void passwd(CommandLine.Arguments arguments) throws IOException {
        String target = arguments.positional().isEmpty() ? profile.username() : arguments.positional().getFirst();
        boolean ownAccount = target.equals(profile.username());
        char[] current = ownAccount ? askSecret("Contraseña actual: ") : new char[0];
        char[] password = null;
        char[] confirmation = null;
        try {
            password = askSecret("Nueva contraseña: ");
            confirmation = askSecret("Confirmar contraseña: ");
            client.changePassword(target, current, password, confirmation);
            printSuccess("Contraseña actualizada para " + sanitize(target));
        } finally {
            Arrays.fill(current, '\0');
            clearSecret(password);
            clearSecret(confirmation);
        }
    }

    private void useradd(CommandLine.Arguments arguments) throws IOException {
        if (profile.uid() != 0) {
            printError("acceso denegado: useradd es solo para root");
            return;
        }
        String username = arguments.positional().getFirst();
        String group = arguments.options().getOrDefault("--group", "");
        String fullName = ask("Nombre completo: ");
        char[] password = askSecret("Contraseña: ");
        char[] confirmation = null;
        try {
            confirmation = askSecret("Confirmar contraseña: ");
            client.createUser(username, group, fullName, password, confirmation);
            printSuccess("Usuario creado: " + sanitize(username) + " (HOME /user/" + sanitize(username) + ")");
        } finally {
            Arrays.fill(password, '\0');
            clearSecret(confirmation);
        }
    }

    private void groupadd(CommandLine.Arguments arguments) throws IOException {
        if (profile.uid() != 0) {
            printError("acceso denegado: groupadd es solo para root");
            return;
        }
        String name = arguments.positional().getFirst();
        client.createGroup(name);
        printSuccess("Grupo creado: " + sanitize(name));
    }

    private void mkdir(CommandLine.Arguments arguments) throws IOException {
        client.makeDirectories(arguments.positional());
        printSuccess("Directorios creados: " + arguments.positional().size());
    }

    private void touch(CommandLine.Arguments arguments) throws IOException {
        String path = arguments.positional().getFirst();
        client.touch(path);
        printSuccess("Archivo creado: " + sanitize(path));
    }

    private static final DateTimeFormatter LISTING_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());
    private static final String LISTING_ROW = "%-5s %-9s %-12s %-12s %10s  %-16s  %s";

    private void ls(CommandLine.Arguments arguments) throws IOException {
        boolean recursive = arguments.flags().contains("-R");
        String path = arguments.positional().isEmpty() ? "." : arguments.positional().getFirst();
        List<RuntimeClient.Listed> items = client.list(path, recursive);
        if (items.isEmpty()) {
            printStyled("(directorio vacío)", AttributedStyle.BRIGHT);
            return;
        }
        printStyled(String.format(LISTING_ROW, "TIPO", "PERMISOS", "DUEÑO", "GRUPO", "TAMAÑO", "MODIFICADO", "NOMBRE"),
                AttributedStyle.CYAN);
        for (RuntimeClient.Listed item : items) {
            String name = "  ".repeat(item.depth()) + sanitize(item.name()) + (item.type() == 2 ? "/" : "");
            if (item.type() == 3) {
                name += " -> " + sanitize(item.target());
            }
            if (item.denied()) {
                name += "  [sin acceso: contenido omitido]";
            }
            String time = LISTING_TIME.format(Instant.ofEpochMilli(item.modified()));
            String row = String.format(LISTING_ROW, typeLabel(item.type()), modeText(item.mode()),
                    sanitize(item.owner()), sanitize(item.group()), item.size(), time, name);
            if (item.denied()) {
                printStyled(row, AttributedStyle.YELLOW);
            } else if (item.type() == 2) {
                printStyled(row, AttributedStyle.BLUE);
            } else if (item.type() == 3) {
                printStyled(row, AttributedStyle.MAGENTA);
            } else {
                print(row);
            }
        }
    }

    private static String typeLabel(int type) {
        return switch (type) {
            case 1 -> "file";
            case 2 -> "dir";
            default -> "link";
        };
    }

    /** Owner and group digits as rwx text plus the octal value, for example "rwxr-x 75". */
    static String modeText(int mode) {
        return Fcb.modeText(mode);
    }

    private void rm(CommandLine.Arguments arguments) throws IOException {
        String target = arguments.positional().getFirst();
        client.remove(target, arguments.flags().contains("-R"));
        printSuccess("Eliminado: " + sanitize(target));
    }

    private void mv(CommandLine.Arguments arguments) throws IOException {
        String source = arguments.positional().get(0);
        String destination = arguments.positional().get(1);
        client.move(source, destination);
        printSuccess("Movido: " + sanitize(source) + " -> " + sanitize(destination));
    }

    private void whereis(CommandLine.Arguments arguments) throws IOException {
        String name = arguments.positional().getFirst();
        String path = arguments.positional().size() == 2 ? arguments.positional().get(1) : ".";
        RuntimeClient.Search search = client.whereis(name, path);
        if (search.paths().isEmpty()) {
            print("Sin coincidencias para " + sanitize(name));
        }
        for (String match : search.paths()) {
            print(sanitize(match));
        }
        if (search.skipped() > 0) {
            printStyled("Aviso: se omitieron " + search.skipped() + " directorios sin permiso de lectura y recorrido",
                    AttributedStyle.YELLOW);
        }
        if (search.truncated()) {
            printStyled("Aviso: resultado truncado al límite de 8 MiB de la respuesta", AttributedStyle.YELLOW);
        }
    }

    private void ln(CommandLine.Arguments arguments) throws IOException {
        String target = arguments.positional().get(0);
        String link = arguments.positional().get(1);
        client.link(target, link);
        printSuccess("Link creado: " + sanitize(link) + " -> " + sanitize(target));
    }

    private void chmod(CommandLine.Arguments arguments) throws IOException {
        String modeText = arguments.positional().get(0);
        String path = arguments.positional().get(1);
        int mode = parseMode(modeText);
        client.changeMode(mode, path);
        printSuccess("Permisos de " + sanitize(path) + ": " + modeText(mode));
    }

    /** Exactly two octal digits, owner then group, for example "75". */
    static int parseMode(String text) {
        if (!text.matches("[0-7]{2}")) {
            throw new IllegalArgumentException("el modo debe tener exactamente dos dígitos del 0 al 7 (ej. 75)");
        }
        int owner = text.charAt(0) - '0';
        int group = text.charAt(1) - '0';
        return (owner << 3) | group;
    }

    private void chown(CommandLine.Arguments arguments) throws IOException {
        String username = arguments.positional().get(0);
        String path = arguments.positional().get(1);
        client.changeOwner(username, path, arguments.flags().contains("-R"));
        printSuccess("Dueño de " + sanitize(path) + ": " + sanitize(username));
    }

    private void chgrp(CommandLine.Arguments arguments) throws IOException {
        String groupName = arguments.positional().get(0);
        String path = arguments.positional().get(1);
        client.changeGroup(groupName, path, arguments.flags().contains("-R"));
        printSuccess("Grupo de " + sanitize(path) + ": " + sanitize(groupName));
    }

    /** Range size for cat and less; the Runtime accepts at most 64 KiB per read. */
    static final int READ_CHUNK = 64 * 1024;

    private void cat(CommandLine.Arguments arguments) throws IOException {
        UUID handle = client.openRead(arguments.positional().getFirst());
        try {
            var decoder = new Utf8Stream();
            long offset = 0;
            String lastText = "";
            boolean last = false;
            while (!last) {
                byte[] chunk = client.readRange(handle, offset, READ_CHUNK);
                offset += chunk.length;
                last = chunk.length < READ_CHUNK;
                String text = sanitizeText(decoder.decode(chunk, last));
                if (!text.isEmpty()) {
                    terminal.writer().print(text);
                    lastText = text;
                }
            }
            if (offset == 0) {
                printStyled("(archivo vacío)", AttributedStyle.BRIGHT);
            } else if (!lastText.endsWith("\n")) {
                terminal.writer().println();
            }
            terminal.flush();
        } finally {
            client.closeFile(handle);
        }
    }

    private void less(CommandLine.Arguments arguments) throws IOException {
        String path = arguments.positional().getFirst();
        UUID handle = client.openRead(path);
        try {
            Pager.Source source = (offset, length) -> client.readRange(handle, offset, length);
            new Pager(terminal, sanitize(path), source, this::ask).run();
        } finally {
            client.closeFile(handle);
        }
    }

    private void note(CommandLine.Arguments arguments) throws IOException {
        String path = arguments.positional().getFirst();
        UUID handle = client.openEdit(path);
        boolean connected = true;
        try {
            byte[] content = load(handle);
            if (content == null) {
                printError("el archivo supera 1 MiB, el máximo del editor");
                return;
            }
            String text = new String(content, StandardCharsets.UTF_8);
            Editor.Store store = bytes -> client.save(handle, bytes);
            Editor.Result result = new Editor(terminal, sanitize(path), text, store, this::ask).run();
            switch (result) {
                case SAVED -> printSuccess("Guardado: " + sanitize(path));
                case DISCARDED -> print("Cambios descartados; el archivo no cambió.");
                case UNCHANGED -> print("Sin cambios.");
            }
        } catch (IOException e) {
            // After a lost connection there is no handle to close; the Runtime already released it.
            connected = e instanceof RuntimeClient.Failure;
            throw e;
        } finally {
            if (connected) {
                client.closeFile(handle);
            }
        }
    }

    /** The whole file through the WRITE handle, or null when it exceeds the editor limit. */
    private byte[] load(UUID handle) throws IOException {
        var content = new ByteArrayOutputStream();
        while (true) {
            byte[] chunk = client.readRange(handle, content.size(), READ_CHUNK);
            content.write(chunk);
            if (content.size() > Editor.MAX_BYTES) {
                return null;
            }
            if (chunk.length < READ_CHUNK) {
                return content.toByteArray();
            }
        }
    }

    private static final String OPEN_FILE_ROW = "%-8s  %-12s %-5s  %-16s  %s";

    private void viewFilesOpen(CommandLine.Arguments arguments) throws IOException {
        RuntimeClient.OpenFiles view = client.openFiles();
        print("Archivos abiertos: " + view.files() + "  (handles: " + view.handles() + ")");
        if (profile.uid() != 0) {
            if (view.handles() > 0) {
                printStyled("El detalle por sesión solo lo ve root.", AttributedStyle.BRIGHT);
            }
            return;
        }
        if (view.detail().isEmpty()) {
            return;
        }
        printStyled(String.format(OPEN_FILE_ROW, "SESIÓN", "USUARIO", "MODO", "DESDE", "RUTA"), AttributedStyle.CYAN);
        for (RuntimeClient.OpenFile item : view.detail()) {
            String session = item.session().toString().substring(0, 8);
            String mode = item.write() ? "WRITE" : "READ";
            String opened = LISTING_TIME.format(Instant.ofEpochMilli(item.opened()));
            print(String.format(OPEN_FILE_ROW, session, sanitize(item.username()), mode, opened, sanitize(item.path())));
        }
    }

    // ---- Visualization (FS-F12) ------------------------------------------------------------

    private static final String INSPECT_HELP = "Estructuras internas, solo root: mbr | superblock | "
            + "bitmap [start] [count] | block id | fcb | file path | directories [path] | users | groups | "
            + "sessions | runtime | integrity";
    /** inspectFS view names in the order of their protocol codes 1 to 12. */
    private static final List<String> INSPECT_VIEWS = List.of("mbr", "superblock", "bitmap", "block", "fcb",
            "file", "directories", "users", "groups", "sessions", "runtime", "integrity");
    private static final int DEFAULT_BITMAP_COUNT = 1024;

    private void infoFS(CommandLine.Arguments arguments) throws IOException {
        ReportView.render(terminal, client.info());
    }

    private void viewFCB(CommandLine.Arguments arguments) throws IOException {
        String path = arguments.positional().getFirst();
        ReportView.render(terminal, client.viewFcb(path));
    }

    private void inspectFS(CommandLine.Arguments arguments) throws IOException {
        List<String> positional = arguments.positional();
        String viewName = positional.getFirst();
        int viewIndex = INSPECT_VIEWS.indexOf(viewName);
        if (viewIndex < 0) {
            throw new IllegalArgumentException("vista desconocida: " + sanitize(viewName) + " (use help inspectFS)");
        }
        List<String> rest = positional.subList(1, positional.size());
        int start = 0;
        int count = 0;
        String path = "";
        switch (viewName) {
            case "bitmap" -> {
                requireArguments(rest, 0, 2);
                if (rest.size() >= 1) {
                    start = number(rest.get(0));
                }
                count = DEFAULT_BITMAP_COUNT;
                if (rest.size() == 2) {
                    count = number(rest.get(1));
                }
            }
            case "block" -> {
                requireArguments(rest, 1, 1);
                start = number(rest.getFirst());
            }
            case "file" -> {
                requireArguments(rest, 1, 1);
                path = rest.getFirst();
            }
            case "directories" -> {
                requireArguments(rest, 0, 1);
                path = "/";
                if (rest.size() == 1) {
                    path = rest.getFirst();
                }
            }
            default -> requireArguments(rest, 0, 0);
        }
        int viewCode = viewIndex + 1;
        ReportView.render(terminal, client.inspect(viewCode, start, count, path));
    }

    private static void requireArguments(List<String> rest, int minimum, int maximum) {
        if (rest.size() < minimum || rest.size() > maximum) {
            throw new IllegalArgumentException("argumentos inválidos para esta vista (use help inspectFS)");
        }
    }

    private static int number(String text) {
        if (!text.matches("[0-9]{1,9}")) {
            throw new IllegalArgumentException("se esperaba un número entero no negativo: " + sanitize(text));
        }
        return Integer.parseInt(text);
    }

    // ---- Input and output ----------------------------------------------------------------

    String ask(String question) {
        return promptReader.readLine(question);
    }

    // shortcut: LineReader returns an immutable String that cannot be cleared; replace with raw reads if required.
    char[] askSecret(String question) {
        // A dumb terminal (IDE console, redirected input) cannot hide input; masking there only redraws noise.
        boolean dumbTerminal = terminal.getType().startsWith(Terminal.TYPE_DUMB);
        Character mask = dumbTerminal ? null : '*';
        String typed = promptReader.readLine(question, mask);
        return typed.toCharArray();
    }

    private static void clearSecret(char[] secret) {
        if (secret != null) {
            Arrays.fill(secret, '\0');
        }
    }

    void print(String text) {
        terminal.writer().println(text);
        terminal.flush();
    }

    void printSuccess(String text) {
        printStyled(text, AttributedStyle.GREEN);
    }

    void printError(String text) {
        printStyled("Error: " + text, AttributedStyle.RED);
    }

    private void printStyled(String text, int color) {
        var styled = new AttributedString(text, AttributedStyle.DEFAULT.foreground(color));
        terminal.writer().println(styled.toAnsi(terminal));
        terminal.flush();
    }

    /** Replaces control characters so stored names cannot inject terminal sequences. */
    static String sanitize(String text) {
        return text.replaceAll("\\p{Cc}", "?");
    }

    /** Like sanitize, but keeps line breaks and tabs so file content keeps its layout. */
    static String sanitizeText(String text) {
        return text.replaceAll("[\\p{Cc}&&[^\\n\\t]]", "?");
    }

    static String failureMessage(RuntimeClient.Failure failure) {
        String message = switch (failure.code) {
            case 1 -> "autenticación fallida";
            case 2 -> "acceso denegado";
            case 3 -> "error de protocolo";
            case 4 -> "solicitud inválida (revise nombres, rutas, grupo o contraseña)";
            case 5 -> "se alcanzó el límite de conexiones";
            case 6 -> "el recurso está abierto por una sesión";
            case 7 -> "operación no completada";
            case 8 -> "el runtime se está deteniendo";
            case 9 -> "el almacenamiento está en estado FAULTED";
            case 10 -> "no existe";
            case 11 -> "tipo de recurso inválido para esta operación";
            case 12 -> "ya existe un recurso con ese nombre";
            case 13 -> "el directorio no está vacío (use -R)";
            case 14 -> "recurso protegido del sistema o HOME registrado";
            case 15 -> "el directorio es el directorio actual de una sesión";
            case 16 -> "espacio, tabla o límite de transacción (32 MiB) insuficiente";
            case 17 -> "el link apunta a un recurso que ya no existe";
            case 18 -> "demasiados links encadenados o un ciclo de links (máx. 40)";
            default -> "error " + failure.code;
        };
        String outcome = switch (failure.outcome) {
            case 1 -> " (cambios revertidos)";
            case 2 -> " (estado persistente indeterminado)";
            default -> "";
        };
        return message + outcome;
    }
}
