/*
 * Dirige el diálogo de format. Recoge geometría y credenciales, muestra el layout y solicita
 * confirmación antes del bootstrap.
 */
package io.github.rajami1205.filesystem.presentation;

import io.github.rajami1205.filesystem.application.RuntimeClient;
import io.github.rajami1205.filesystem.model.disk.DiskGeometry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Arrays;

/** Asistente de formato. Presenta el layout y sólo crea la imagen después de la confirmación. */
final class FormatWizard {
    private static final long MEBIBYTE = 1L << 20;
    private static final int DEFAULT_CAPACITY_MIB = 10;
    private static final int DEFAULT_BLOCK_SIZE = 512;
    private static final int MAX_VOLUME_BYTES = 64;

    private final Shell shell;

    /**
     * Vincula el asistente con la interfaz de terminal.
     *
     * @param shell intérprete que conduce el diálogo
     */
    FormatWizard(Shell shell) {
        this.shell = shell;
    }

    /**
     * Recoge los parámetros de formato y pide confirmación. Devuelve el cliente autenticado como root
     * o null ante cancelación o rechazo.
     *
     * @return cliente conectado al Runtime
     * @throws IOException si falla la operación de entrada o salida
     */
    RuntimeClient run() throws IOException {
        Path diskPath = askDiskPath();
        if (diskPath == null) {
            return null;
        }
        String volume = askVolume();
        if (volume == null) {
            return null;
        }
        DiskGeometry geometry = askGeometry();
        if (geometry == null) {
            return null;
        }
        shell.print("Asignación: INDEXED");
        char[] password = shell.askSecret("Contraseña de root: ");
        char[] confirmation = shell.askSecret("Confirmar contraseña: ");
        try {
            if (!Arrays.equals(password, confirmation)) {
                shell.printError("las contraseñas no coinciden; no se creó nada");
                return null;
            }
            printLayout(geometry);
            String answer = shell.ask("¿Formatear? (S/N): ").strip();
            if (!answer.equalsIgnoreCase("S")) {
                shell.print("Formato cancelado; no se creó nada.");
                return null;
            }
            return formatAndLogin(diskPath, geometry, volume, password, confirmation);
        } finally {
            Arrays.fill(password, '\0');
            Arrays.fill(confirmation, '\0');
        }
    }

    /**
     * Solicita la ruta de la imagen.
     *
     * @return ruta del archivo
     */
    private Path askDiskPath() {
        String typed = shell.ask("Archivo del disco: ").strip();
        if (typed.isEmpty()) {
            shell.printError("el nombre del archivo es obligatorio");
            return null;
        }
        Path diskPath;
        try {
            diskPath = Path.of(typed);
        } catch (InvalidPathException invalid) {
            shell.printError("ruta de archivo inválida");
            return null;
        }
        if (Files.exists(diskPath)) {
            shell.printError("el archivo ya existe; format nunca sobrescribe");
            return null;
        }
        return diskPath;
    }

    /**
     * Solicita el nombre del volumen.
     *
     * @return el nombre del volumen
     */
    private String askVolume() {
        String volume = shell.ask("Nombre del volumen: ");
        int bytes = volume.getBytes(StandardCharsets.UTF_8).length;
        if (bytes == 0 || bytes > MAX_VOLUME_BYTES) {
            shell.printError("el nombre del volumen debe tener entre 1 y 64 bytes");
            return null;
        }
        return volume;
    }

    /**
     * Recoge y valida la geometría.
     *
     * @return geometría del volumen
     */
    private DiskGeometry askGeometry() {
        try {
            int capacityMib = askNumber("Capacidad en MiB (1-1024) [" + DEFAULT_CAPACITY_MIB + "]: ", DEFAULT_CAPACITY_MIB);
            int blockSize = askNumber("Tamaño de bloque (512/1024/2048/4096) [" + DEFAULT_BLOCK_SIZE + "]: ", DEFAULT_BLOCK_SIZE);
            long diskBytes = capacityMib * MEBIBYTE;
            return new DiskGeometry(diskBytes, blockSize);
        } catch (IllegalArgumentException invalid) {
            shell.printError("capacidad o tamaño de bloque inválido");
            return null;
        }
    }

    /**
     * Lee un valor numérico con su valor predeterminado.
     *
     * @param question pregunta que se presenta
     * @param defaultValue valor predeterminado
     * @return un valor numérico con su valor predeterminado
     */
    private int askNumber(String question, int defaultValue) {
        String typed = shell.ask(question).strip();
        if (typed.isEmpty()) {
            return defaultValue;
        }
        return Integer.parseInt(typed);
    }

    /**
     * Presenta las regiones calculadas antes del formato.
     *
     * @param geometry geometría validada del disco
     */
    private void printLayout(DiskGeometry geometry) {
        shell.print("");
        shell.print("Vista previa del layout (" + geometry.diskBytes() + " B, bloque " + geometry.blockSize()
                + " B, " + geometry.totalBlocks() + " bloques):");
        printRegion("MBR", 0, 1);
        printRegion("Superblock", 1, 2);
        printRegion("Bitmap", DiskGeometry.BITMAP_START, geometry.userStart());
        printRegion("Usuarios", geometry.userStart(), geometry.groupStart());
        printRegion("Grupos", geometry.groupStart(), geometry.fcbStart());
        printRegion("FCBs", geometry.fcbStart(), geometry.firstAllocatable());
        printRegion("Datos", geometry.firstAllocatable(), geometry.totalBlocks());
        shell.print("  Capacidad de FCBs: " + geometry.fcbCapacity());
    }

    /**
     * Muestra los límites de una región del disco.
     *
     * @param name nombre exacto que se procesa
     * @param firstBlock primer bloque de la región
     * @param endBlock límite final de la región
     */
    private void printRegion(String name, int firstBlock, int endBlock) {
        int lastBlock = endBlock - 1;
        int count = endBlock - firstBlock;
        shell.print(String.format("  %-11s bloques %d-%d (%d)", name, firstBlock, lastBlock, count));
    }

    /**
     * Solicita el formato y abre la Session inicial.
     *
     * @param diskPath ruta de la imagen
     * @param geometry geometría validada del disco
     * @param volume nombre del volumen
     * @param password contraseña recibida
     * @param confirmation confirmación de la nueva contraseña
     * @return cliente conectado al Runtime
     * @throws IOException si falla la operación de entrada o salida
     */
    private RuntimeClient formatAndLogin(Path diskPath, DiskGeometry geometry, String volume,
                                         char[] password, char[] confirmation) throws IOException {
        RuntimeClient client;
        try {
            client = RuntimeClient.format(diskPath, geometry, volume, password, confirmation);
        } catch (RuntimeClient.StartupFailure failure) {
            shell.printError(startupMessage(failure.result, diskPath));
            return null;
        } catch (IllegalArgumentException invalid) {
            shell.printError("contraseña inválida (1 a 128 caracteres, sin caracteres de control)");
            return null;
        }
        try {
            // La primera Session utiliza las credenciales de root introducidas al formatear.
            client.login("root", password);
            return client;
        } catch (IOException | RuntimeException failure) {
            client.close();
            throw failure;
        }
    }

    /**
     * Traduce el fallo de arranque para el usuario.
     *
     * @param result resultado observado
     * @param diskPath ruta de la imagen
     * @return el fallo de arranque para el usuario
     */
    private static String startupMessage(int result, Path diskPath) {
        return switch (result) {
            case 1 -> "el archivo ya existe; no se modificó";
            case 3 -> "resultado desconocido: revise el archivo antes de reintentar";
            case 4 -> "el disco quedó formateado pero el runtime no está disponible; móntelo con: java myFileSystem "
                    + Shell.sanitize(diskPath.toString());
            default -> "no se pudo formatear (datos inválidos o error de E/S); si quedó un archivo incompleto, "
                    + "elimínelo manualmente";
        };
    }
}
