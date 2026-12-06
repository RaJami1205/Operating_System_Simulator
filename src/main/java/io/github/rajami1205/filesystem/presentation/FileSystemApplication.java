/*
 * Inicia la presentación de terminal del File System. Configura JLine, el montaje opcional y el
 * ciclo de vida del shell.
 */
package io.github.rajami1205.filesystem.presentation;

import io.github.rajami1205.filesystem.application.RuntimeClient;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import org.jline.reader.EndOfFileException;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

public final class FileSystemApplication {
    private static final int EXIT_OK = 0;
    private static final int EXIT_FAILURE = 1;
    private static final int EXIT_USAGE = 2;

    /** Impide construir el punto de entrada. */
    private FileSystemApplication() {}

    /**
     * Configura JLine y ejecuta el shell tras validar los argumentos.
     *
     * @param args argumentos de la llamada
     */
    public static void main(String[] args) {
        if (args.length > 1 || (args.length == 1 && args[0].isBlank())) {
            System.err.println("Uso: java myFileSystem [disco.fs]");
            System.exit(EXIT_USAGE);
        }
        int status;
        // dumb(true) admite la consola de IDE o entrada redirigida sin el aviso de JLine.
        try (Terminal terminal = TerminalBuilder.builder().system(true).dumb(true).build()) {
            var shell = new Shell(terminal);
            status = start(shell, args);
            if (status == EXIT_OK) {
                shell.run();
            }
        } catch (IOException terminalUnavailable) {
            System.err.println("No se pudo abrir la terminal");
            status = EXIT_FAILURE;
        }
        System.exit(status);
    }

    /**
     * Monta y autentica si se suministra una imagen al launcher. Sin argumentos inicia el shell sin
     * montar. Con imagen monta y autentica sin ejecutar format.
     *
     * @param shell intérprete que conduce el diálogo
     * @param args argumentos de la llamada
     * @return código de salida del arranque
     */
    private static int start(Shell shell, String[] args) {
        if (args.length == 0) {
            return EXIT_OK;
        }
        String shownPath = Shell.sanitize(args[0]);
        Path diskPath;
        try {
            diskPath = Path.of(args[0]);
        } catch (InvalidPathException invalid) {
            shell.printError("ruta de disco inválida: " + shownPath);
            return EXIT_FAILURE;
        }
        if (!Files.isRegularFile(diskPath)) {
            shell.printError("no existe el disco " + shownPath + " (use format sin argumentos para crearlo)");
            return EXIT_FAILURE;
        }
        RuntimeClient client;
        try {
            client = RuntimeClient.mount(diskPath);
        } catch (IOException | RuntimeException failure) {
            shell.printError("no se pudo montar " + shownPath + ": disco inválido, incompleto o runtime no disponible");
            return EXIT_FAILURE;
        }
        try {
            if (shell.login(client)) {
                return EXIT_OK;
            }
            shell.printError("demasiados intentos fallidos");
        } catch (UserInterruptException | EndOfFileException cancelled) {
            shell.printError("inicio de sesión cancelado");
        } catch (IOException lost) {
            shell.printError("se perdió la conexión con el runtime");
        }
        closeQuietly(client);
        return EXIT_FAILURE;
    }

    /**
     * Cierra el recurso durante la salida.
     *
     * @param client participante cliente del Handshake
     */
    private static void closeQuietly(RuntimeClient client) {
        try {
            client.exit();
        } catch (IOException alreadyClosed) {
            // El Runtime también libera la Session al desconectar.
        }
    }
}
