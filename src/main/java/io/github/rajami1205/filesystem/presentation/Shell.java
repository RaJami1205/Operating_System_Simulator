package io.github.rajami1205.filesystem.presentation;

import io.github.rajami1205.filesystem.application.RuntimeClient;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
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
                   int minimumArguments, int maximumArguments, Set<String> valueOptions, Handler handler) {}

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
                        Availability.UNMOUNTED, 0, 0, Set.of(), this::format),
                new Command("help", "help [command]", "Muestra los comandos o la ayuda de uno",
                        Availability.ALWAYS, 0, 1, Set.of(), this::help),
                new Command("clear", "clear", "Limpia la pantalla",
                        Availability.ALWAYS, 0, 0, Set.of(), this::clear),
                new Command("exit", "exit", "Cierra la sesión y sale",
                        Availability.ALWAYS, 0, 0, Set.of(), this::exit),
                new Command("whoami", "whoami", "Muestra el usuario actual",
                        Availability.MOUNTED, 0, 0, Set.of(), this::whoami),
                new Command("pwd", "pwd", "Muestra el directorio actual",
                        Availability.MOUNTED, 0, 0, Set.of(), this::pwd),
                new Command("cd", "cd path", "Cambia el directorio actual",
                        Availability.MOUNTED, 1, 1, Set.of(), this::cd),
                new Command("su", "su [username]", "Cambia de usuario (root por defecto)",
                        Availability.MOUNTED, 0, 1, Set.of(), this::su),
                new Command("passwd", "passwd [username]", "Cambia una contraseña",
                        Availability.MOUNTED, 0, 1, Set.of(), this::passwd),
                new Command("useradd", "useradd username [--group groupname]", "Crea un usuario (solo root)",
                        Availability.MOUNTED, 1, 1, Set.of("--group"), this::useradd),
                new Command("groupadd", "groupadd groupname", "Crea un grupo (solo root)",
                        Availability.MOUNTED, 1, 1, Set.of(), this::groupadd));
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
            CommandLine.Arguments arguments = CommandLine.arguments(rest, command.valueOptions());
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

    static String failureMessage(RuntimeClient.Failure failure) {
        String message = switch (failure.code) {
            case 1 -> "autenticación fallida";
            case 2 -> "acceso denegado";
            case 3 -> "error de protocolo";
            case 4 -> "solicitud inválida (revise nombres, grupo, contraseña o capacidad)";
            case 5 -> "se alcanzó el límite de conexiones";
            case 6 -> "el recurso está en uso";
            case 7 -> "operación no completada";
            case 8 -> "el runtime se está deteniendo";
            case 9 -> "el almacenamiento está en estado FAULTED";
            case 10 -> "no existe";
            case 11 -> "tipo inválido (no es un directorio)";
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
