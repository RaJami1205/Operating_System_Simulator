/*
 * Conduce la Session interactiva de Project III. Analiza comandos, solicita operaciones al Runtime
 * y presenta datos autorizados en el terminal.
 */
package io.github.rajami1205.filesystem.presentation;

import io.github.rajami1205.filesystem.application.Report;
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

/**
 * Intérprete interactivo. El cliente analiza y presenta la entrada. El Runtime vuelve a validar
 * las operaciones.
 */
final class Shell {
    enum Availability { UNMOUNTED, MOUNTED, ALWAYS }

    @FunctionalInterface
    interface Handler {
        /**
         * Ejecuta el comando con los argumentos analizados.
         *
         * @param arguments argumentos del comando
         * @throws IOException si falla la operación de entrada o salida
         */
        void run(CommandLine.Arguments arguments) throws IOException; }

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

    /**
     * Configura lectores separados para comandos y respuestas privadas del terminal.
     *
     * @param terminal terminal de la Session
     */
    Shell(Terminal terminal) {
        this.terminal = terminal;
        this.commandReader = LineReaderBuilder.builder()
                .terminal(terminal)
                .variable(LineReader.HISTORY_SIZE, HISTORY_SIZE)
                .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
                .build();
        // Las respuestas del asistente y las credenciales quedan fuera del historial.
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
                new Command("viewFilesOpen", "viewFilesOpen", "Muestra el total de archivos abiertos",
                        Availability.MOUNTED, 0, 0, Set.of(), Set.of(), this::viewFilesOpen),
                new Command("infoFS", "infoFS", "Muestra el nombre, el tamaño, el espacio utilizado y el disponible",
                        Availability.MOUNTED, 0, 0, Set.of(), Set.of(), this::infoFS),
                new Command("inspectFS","inspectFS mbr|superblock|bitmap [start] [count]|block blockId|fcb|file path|directories [path]|users|groups|sessions|runtime|integrity",
                        "Inspección física y lógica (root)",Availability.MOUNTED,1,3,Set.of(),Set.of(),this::inspect),
                new Command("viewFCB", "viewFCB path", "Muestra el FCB de un archivo, directorio o link",
                        Availability.MOUNTED, 1, 1, Set.of(), Set.of(), this::viewFCB));
    }

    // Inicio de Session.

    /**
     * Solicita las credenciales para iniciar una Session. Autentica en el Runtime montado y devuelve
     * false al agotar los intentos.
     *
     * @param mountedClient cliente conectado al volumen
     * @return true si se autenticó la Session
     * @throws IOException si falla la operación de entrada o salida
     */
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

    /**
     * Vincula la Session autenticada al intérprete.
     *
     * @param mountedClient cliente conectado al volumen
     * @throws IOException si falla la operación de entrada o salida
     */
    void attach(RuntimeClient mountedClient) throws IOException {
        client = mountedClient;
        refreshProfile();
    }

    // Bucle principal.

    /** Lee y despacha comandos hasta finalizar la Session. */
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

    /**
     * Analiza la entrada y ejecuta el comando disponible.
     *
     * @param line línea de entrada
     */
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

    /**
     * Informa de la pérdida de conexión con el Runtime.
     *
     * @param lost fallo de conexión observado
     */
    private void reportLostConnection(IOException lost) {
        if ("OUTCOME_UNKNOWN".equals(lost.getMessage())) {
            printError("se perdió la respuesta: resultado desconocido, verifique antes de reintentar");
        } else {
            printError("se perdió la conexión con el runtime");
        }
        running = false;
    }

    /**
     * Localiza el comando registrado por nombre.
     *
     * @param name nombre exacto que se procesa
     * @return comando registrado
     */
    private Command find(String name) {
        for (Command command : commands) {
            if (command.name().equals(name)) {
                return command;
            }
        }
        return null;
    }

    /**
     * Comprueba si el comando está disponible en el contexto actual.
     *
     * @param command comando seleccionado
     * @return true si el comando puede ejecutarse en el contexto actual
     */
    private boolean availableNow(Command command) {
        boolean mounted = client != null;
        return switch (command.availability()) {
            case ALWAYS -> true;
            case MOUNTED -> mounted;
            case UNMOUNTED -> !mounted;
        };
    }

    /**
     * Construye el prompt del contexto vigente.
     *
     * @return el prompt del contexto vigente
     */
    private String prompt() {
        if (client == null) {
            return "myFS [unmounted]> ";
        }
        String symbol = profile.uid() == 0 ? "# " : "$ ";
        return sanitize(profile.username()) + "@" + sanitize(profile.volume()) + ":" + sanitize(profile.cwdPath()) + symbol;
    }

    /**
     * Actualiza el perfil de la Session.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
    private void refreshProfile() throws IOException {
        profile = client.profile();
    }

    // Comandos.

    /**
     * Ejecuta el asistente de formato.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
    private void format(CommandLine.Arguments arguments) throws IOException {
        RuntimeClient formatted = new FormatWizard(this).run();
        if (formatted != null) {
            attach(formatted);
            printSuccess("Disco formateado. Sesión iniciada como root.");
        }
    }

    /**
     * Muestra los comandos disponibles.
     *
     * @param arguments argumentos del comando
     */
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

    /**
     * Limpia la pantalla del terminal.
     *
     * @param arguments argumentos del comando
     */
    private void clear(CommandLine.Arguments arguments) {
        terminal.puts(InfoCmp.Capability.clear_screen);
        terminal.flush();
    }

    /** Limpia el historial local. */
    private void clearHistory() {
        try {
            commandReader.getHistory().purge();
        } catch (IOException neverPersisted) {
            // El historial reside en memoria y purge sólo limpia esa memoria.
        }
    }

    /**
     * Termina la Session del intérprete.
     *
     * @param arguments argumentos del comando
     */
    private void exit(CommandLine.Arguments arguments) {
        running = false;
        clearHistory();
        if (client == null) {
            return;
        }
        try {
            client.exit();
        } catch (IOException alreadyClosed) {
            // El Runtime también libera esta Session al desconectar.
        }
        client = null;
    }

    /**
     * Muestra el perfil autenticado.
     *
     * @param arguments argumentos del comando
     */
    private void whoami(CommandLine.Arguments arguments) {
        print("username: " + sanitize(profile.username()));
        print("Full name: " + sanitize(profile.fullName()));
        print("Group: " + sanitize(profile.group()));
    }

    /**
     * Muestra la ruta del directorio actual.
     *
     * @param arguments argumentos del comando
     */
    private void pwd(CommandLine.Arguments arguments) {
        print(sanitize(profile.cwdPath()));
    }

    /**
     * Cambia el directorio de trabajo.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
    private void cd(CommandLine.Arguments arguments) throws IOException {
        client.setCwd(arguments.positional().getFirst());
    }

    /**
     * Autentica la nueva identidad de la Session.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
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

    /**
     * Solicita el cambio de contraseña.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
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

    /**
     * Recoge los datos de la cuenta y solicita su creación.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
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
            printSuccess("Usuario creado: " + sanitize(username));
        } finally {
            Arrays.fill(password, '\0');
            clearSecret(confirmation);
        }
    }

    /**
     * Solicita crear un grupo.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
    private void groupadd(CommandLine.Arguments arguments) throws IOException {
        if (profile.uid() != 0) {
            printError("acceso denegado: groupadd es solo para root");
            return;
        }
        String name = arguments.positional().getFirst();
        client.createGroup(name);
        printSuccess("Grupo creado: " + sanitize(name));
    }

    /**
     * Solicita crear uno o varios directorios.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
    private void mkdir(CommandLine.Arguments arguments) throws IOException {
        client.makeDirectories(arguments.positional());
        printSuccess("Directorios creados: " + arguments.positional().size());
    }

    /**
     * Solicita crear un archivo vacío.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
    private void touch(CommandLine.Arguments arguments) throws IOException {
        String path = arguments.positional().getFirst();
        client.touch(path);
        printSuccess("Archivo creado: " + sanitize(path));
    }

    private static final DateTimeFormatter LISTING_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());
    /**
     * Presenta los campos de una fila del listado.
     *
     * @param width anchura del elemento
     * @param type tipo que selecciona la operación
     * @param mode modo aplicable a la operación
     * @param owner propietario del recurso
     * @param group grupo asociado
     * @param size tamaño del recurso
     * @param time instante compartido por la operación
     * @param name nombre exacto que se procesa
     * @return los campos de una fila del listado
     */
    static String listingRow(int width,String type,String mode,String owner,String group,String size,String time,String name) {
        String prefix=width<80 ? column(type,5)+" "
                : width<120 ? column(type,5)+" "+column(mode,9)+" "+column(size,10)+" "
                : column(type,5)+" "+column(mode,9)+" "+column(owner,16)+" "+column(group,16)
                        +" "+column(size,12)+" "+column(time,16)+" ";
        var line=new AttributedString(prefix+name);
        if (line.columnLength()<=width) return line.toString();
        return line.columnSubSequence(0,Math.max(0,width-1)).toString()+"…";
    }

    /**
     * Ajusta el campo a las columnas visibles.
     *
     * @param text texto que se procesa
     * @param width anchura del elemento
     * @return campo ajustado al ancho solicitado
     */
    private static String column(String text,int width) {
        var clipped=new AttributedString(text).columnSubSequence(0,width);
        return clipped+" ".repeat(Math.max(0,width-clipped.columnLength()));
    }

    /**
     * Presenta el listado adaptado al ancho del terminal.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
    private void ls(CommandLine.Arguments arguments) throws IOException {
        boolean recursive=arguments.flags().contains("-R");
        String path=arguments.positional().isEmpty() ? "." : arguments.positional().getFirst();
        int width=terminal.getWidth()>0 ? terminal.getWidth() : 80;
        boolean[] first={true};
        client.listPages(path,recursive,items->{
            if(items.isEmpty()) { printStyled("(directorio vacío)",AttributedStyle.BRIGHT); return; }
            if(first[0]) {
                printStyled(listingRow(width,"TIPO","PERMISOS","DUEÑO","GRUPO","TAMAÑO","MODIFICADO","NOMBRE"),AttributedStyle.CYAN);
                first[0]=false;
            }
            for (var item:items) {
                String name="  ".repeat(Math.min(item.depth(),Math.max(1,width/6)))+sanitize(item.name())+(item.type()==2?"/":"");
                if(item.type()==3) name+=" -> "+sanitize(item.target());
                if(item.denied()) name="[sin acceso] "+name;
                String time=LISTING_TIME.format(Instant.ofEpochMilli(item.modified()));
                String row=listingRow(width,typeLabel(item.type()),Fcb.modeText(item.mode()),sanitize(item.owner()),
                        sanitize(item.group()),String.valueOf(item.size()),time,name);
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
        });
    }

    /**
     * Obtiene la etiqueta visible del tipo de recurso.
     *
     * @param type tipo que selecciona la operación
     * @return la etiqueta visible del tipo de recurso
     */
    private static String typeLabel(int type) {
        return switch (type) {
            case 1 -> "file";
            case 2 -> "dir";
            default -> "link";
        };
    }

    /**
     * Solicita eliminar las rutas seleccionadas.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
    private void rm(CommandLine.Arguments arguments) throws IOException {
        String target = arguments.positional().getFirst();
        client.remove(target, arguments.flags().contains("-R"));
        printSuccess("Eliminado: " + sanitize(target));
    }

    /**
     * Solicita mover o renombrar un recurso.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
    private void mv(CommandLine.Arguments arguments) throws IOException {
        String source = arguments.positional().get(0);
        String destination = arguments.positional().get(1);
        client.move(source, destination);
        printSuccess("Movido: " + sanitize(source) + " -> " + sanitize(destination));
    }

    /**
     * Muestra coincidencias de nombre accesibles.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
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

    /**
     * Solicita crear un symbolic link.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
    private void ln(CommandLine.Arguments arguments) throws IOException {
        String target = arguments.positional().get(0);
        String link = arguments.positional().get(1);
        client.link(target, link);
        printSuccess("Link creado: " + sanitize(link) + " -> " + sanitize(target));
    }

    /**
     * Solicita cambiar los permisos.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
    private void chmod(CommandLine.Arguments arguments) throws IOException {
        String modeText = arguments.positional().get(0);
        String path = arguments.positional().get(1);
        int mode = parseMode(modeText);
        client.changeMode(mode, path);
        printSuccess("Permisos de " + sanitize(path) + ": " + Fcb.modeText(mode));
    }

    /**
     * Valida los dos dígitos octales del modo. Exige dos dígitos octales en orden propietario y
     * grupo, por ejemplo 75.
     *
     * @param text texto que se procesa
     * @return máscara correspondiente a los dos dígitos octales
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    static int parseMode(String text) {
        if (!text.matches("[0-7]{2}")) {
            throw new IllegalArgumentException("el modo debe tener exactamente dos dígitos del 0 al 7 (ej. 75)");
        }
        int owner = text.charAt(0) - '0';
        int group = text.charAt(1) - '0';
        return (owner << 3) | group;
    }

    /**
     * Solicita cambiar el propietario.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
    private void chown(CommandLine.Arguments arguments) throws IOException {
        String username = arguments.positional().get(0);
        String path = arguments.positional().get(1);
        client.changeOwner(username, path, arguments.flags().contains("-R"));
        printSuccess("Dueño de " + sanitize(path) + ": " + sanitize(username));
    }

    /**
     * Solicita cambiar el grupo.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
    private void chgrp(CommandLine.Arguments arguments) throws IOException {
        String groupName = arguments.positional().get(0);
        String path = arguments.positional().get(1);
        client.changeGroup(groupName, path, arguments.flags().contains("-R"));
        printSuccess("Grupo de " + sanitize(path) + ": " + sanitize(groupName));
    }

    /** cat y less leen como máximo 64 KiB por solicitud. */
    static final int READ_CHUNK = 64 * 1024;

    /**
     * Muestra el contenido y cierra el READ handle.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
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

    /**
     * Mantiene el READ handle durante la navegación del Pager.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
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

    /**
     * Abre el editor con acceso exclusivo y cierra el handle al salir.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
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
            // Al perder la conexión, el Runtime se ocupa de liberar el handle.
            connected = e instanceof RuntimeClient.Failure;
            throw e;
        } finally {
            if (connected) {
                client.closeFile(handle);
            }
        }
    }

    /**
     * Carga el contenido inicial del archivo abierto. Obtiene el contenido completo por el WRITE
     * handle o null si excede el límite del editor.
     *
     * @param handle identificador del handle de la Session
     * @return contenido completo o null si supera el límite de edición
     * @throws IOException si falla la operación de entrada o salida
     */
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

    /**
     * Presenta la vista autorizada de la Open File Table.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
    private void viewFilesOpen(CommandLine.Arguments arguments) throws IOException {
        printReport(client.openReport());
    }

    // Visualización FS-F12.

    /**
     * Presenta los datos globales del volumen.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
    private void infoFS(CommandLine.Arguments arguments) throws IOException {
        printReport(client.info());
    }

    /**
     * Presenta los metadatos del FCB autorizado.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
    private void viewFCB(CommandLine.Arguments arguments) throws IOException {
        String path = arguments.positional().getFirst();
        int page=0;
        do {
            var report=client.viewFcb(path,page);
            printReport(report);
            page=report.next();
        } while(page!=0);
    }

    /**
     * Presenta las páginas de inspección solicitadas.
     *
     * @param arguments argumentos del comando
     * @throws IOException si falla la operación de entrada o salida
     */
    private void inspect(CommandLine.Arguments arguments) throws IOException {
        int page=0;
        do {
            var report=client.inspection(arguments.positional(),page);
            printReport(report);
            page=report.next();
        } while(page!=0);
    }

    /**
     * Imprime los campos del informe recibido. Imprime un campo por línea y alinea sus valores.
     *
     * @param report informe estructurado
     */
    private void printReport(Report report) {
        printStyled(sanitize(report.title()), AttributedStyle.CYAN);
        int nameWidth = 0;
        for (Report.Field field : report.fields()) {
            nameWidth = Math.max(nameWidth, field.name().length() + 1);
        }
        for (Report.Field field : report.fields()) {
            String label = String.format("%-" + nameWidth + "s", field.name() + ":");
            print("  " + label + "  " + sanitize(field.value()));
        }
    }

    // Entrada y salida.

    /**
     * Solicita una línea de entrada.
     *
     * @param question pregunta que se presenta
     * @return una línea de entrada
     */
    String ask(String question) {
        return promptReader.readLine(question);
    }

    // LineReader entrega un String inmutable que no se puede borrar.
    /**
     * Solicita un secreto mediante entrada protegida.
     *
     * @param question pregunta que se presenta
     * @return caracteres del texto recibido
     */
    char[] askSecret(String question) {
        if (terminal.getType().startsWith(Terminal.TYPE_DUMB)) {
            try {
                var provider = org.jline.terminal.spi.TerminalProvider.load("ffm");
                return dumbSecret(question, System.console() != null && System.console().isTerminal()
                        || provider.isSystemStream(org.jline.terminal.spi.SystemStream.Input));
            } catch (IOException | LinkageError unavailable) {
                printError("No se puede ocultar la contraseña en esta terminal");
                throw new UserInterruptException("");
            }

        }
        var saved = terminal.getAttributes();
        try {
            var hidden = new org.jline.terminal.Attributes(saved);
            hidden.setLocalFlag(org.jline.terminal.Attributes.LocalFlag.ECHO, false);
            terminal.setAttributes(hidden);
            if (terminal.getAttributes().getLocalFlag(org.jline.terminal.Attributes.LocalFlag.ECHO)) {
                printError("No se pudo desactivar el eco");
                throw new UserInterruptException("");
            }
            return promptReader.readLine(question, '*').toCharArray();
        } finally { terminal.setAttributes(saved); }
    }

    /**
     * Lee del pipe sin eco y rechaza la entrada interactiva en un terminal dumb.
     *
     * @param question pregunta que se presenta
     * @param interactive indica si el terminal es interactivo
     * @return caracteres del texto recibido
     * @throws UserInterruptException si el terminal interactivo carece de entrada segura
     */
    char[] dumbSecret(String question,boolean interactive) {
        if (interactive) {
            printError("Esta terminal no permite entrada sin eco");
            throw new UserInterruptException("");
        }
        // Un pipe carece de eco de terminal. El reader simple también evita redibujar la máscara.
        return promptReader.readLine(question).toCharArray();
    }

    /**
     * Borra los caracteres sensibles de la entrada.
     *
     * @param secret caracteres sensibles que se deben borrar
     */
    private static void clearSecret(char[] secret) {
        if (secret != null) {
            Arrays.fill(secret, '\0');
        }
    }

    /**
     * Escribe texto en el terminal.
     *
     * @param text texto que se procesa
     */
    void print(String text) {
        terminal.writer().println(text);
        terminal.flush();
    }

    /**
     * Presenta la confirmación de la operación.
     *
     * @param text texto que se procesa
     */
    void printSuccess(String text) {
        printStyled(text, AttributedStyle.GREEN);
    }

    /**
     * Presenta el error al usuario.
     *
     * @param text texto que se procesa
     */
    void printError(String text) {
        printStyled("Error: " + text, AttributedStyle.RED);
    }

    /**
     * Escribe el mensaje con el estilo disponible.
     *
     * @param text texto que se procesa
     * @param color estilo de color solicitado
     */
    private void printStyled(String text, int color) {
        var styled = new AttributedString(text, AttributedStyle.DEFAULT.foreground(color));
        terminal.writer().println(styled.toAnsi(terminal));
        terminal.flush();
    }

    /**
     * Neutraliza caracteres de control en un campo visible. Sustituye controles para impedir que los
     * nombres inyecten secuencias de terminal.
     *
     * @param text texto que se procesa
     * @return texto con los controles sustituidos
     */
    static String sanitize(String text) {
        return text.replaceAll("\\p{Cc}", "?");
    }

    /**
     * Conserva el layout permitido al mostrar contenido textual. Conserva saltos de línea y
     * tabuladores para respetar el layout del contenido.
     *
     * @param text texto que se procesa
     * @return texto saneado que conserva tabuladores y saltos de línea
     */
    static String sanitizeText(String text) {
        return text.replaceAll("[\\p{Cc}&&[^\\n\\t]]", "?");
    }

    /**
     * Obtiene el mensaje de error que se presenta al usuario.
     *
     * @param failure fallo que se debe conservar
     * @return el mensaje de error que se presenta al usuario
     */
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
