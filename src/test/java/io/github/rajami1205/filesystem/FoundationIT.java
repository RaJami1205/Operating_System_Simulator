/*
 * Verifica el launcher de la Thin Distribution extraída y la independencia de paquetes compilados.
 * Ejercita Sessions y comandos desde procesos externos.
 */
package io.github.rajami1205.filesystem;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class FoundationIT {
    @TempDir Path dir;

    /**
     * Comprueba el launcher usando exclusivamente la distribución extraída.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void extractedLauncherWorksWithOnlyDistributedFiles() throws Exception {
        extractDistribution();
        String unmounted = launch(0, "help\nexit\n");
        assertTrue(unmounted.contains("myFS [unmounted]> "), unmounted);
        assertTrue(unmounted.contains("format"), unmounted);
        assertTrue(launch(0, "").contains("myFS [unmounted]> "), "End of input behaves as exit");
        for (String path : List.of("miDiscoDuro.fs", "mi disco.fs")) {
            assertTrue(launch(1, "", path).contains("no existe el disco " + path));
            assertFalse(Files.exists(dir.resolve(path)));
        }
        assertTrue(launch(2, "", "a", "b").contains("Uso:"));
    }

    /**
     * Verifica formato, montaje y aislamiento entre Sessions del shell.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void shellFormatsMountsAndKeepsSessionsIndependent() throws Exception {
        extractDistribution();
        String formatSession = launch(0, String.join("\n",
                "format", "vol.fs", "Vol", "1", "", "rootpw", "rootpw", "S",
                "whoami", "groupadd profes", "useradd ana --group profes", "Ana Lopez", "anapw", "anapw",
                "su ana", "anapw", "pwd", "useradd x", "exit", ""));
        assertTrue(formatSession.contains("root@Vol:/root# "), formatSession);
        assertTrue(formatSession.contains("username: root"), formatSession);
        assertTrue(formatSession.contains("Full name: root"), formatSession);
        assertTrue(formatSession.contains("Group: root"), formatSession);
        assertTrue(formatSession.contains("Usuario creado: ana"), formatSession);
        assertTrue(formatSession.contains("ana@Vol:/user/ana$ /user/ana"), formatSession);
        assertTrue(formatSession.contains("useradd es solo para root"), formatSession);
        awaitDiskReleased(dir.resolve("vol.fs"));

        String cancelled = launch(0, String.join("\n", "format", "nuevo.fs", "Nuevo", "1", "", "pw", "pw", "N", "exit", ""));
        assertTrue(cancelled.contains("no se cre"), cancelled);
        assertFalse(Files.exists(dir.resolve("nuevo.fs")));

        Path firstOutput = dir.resolve("first.txt");
        Process first = start(firstOutput, "vol.fs");
        try {
            try (OutputStream firstInput = first.getOutputStream()) {
                send(firstInput, "ana\nwrong\nana\nanapw\ncd /user\n");
                awaitOutput(firstOutput, "ana@Vol:/user$ ");
                String second = launch(0, "root\nrootpw\npwd\nexit\n", "vol.fs");
                assertTrue(second.contains("root@Vol:/root# /root"), second);
                send(firstInput, "pwd\nexit\n");
            }
            assertTrue(first.waitFor(30, TimeUnit.SECONDS));
            assertEquals(0, first.exitValue());
        } finally {
            first.destroyForcibly();
        }
        String firstSession = Files.readString(firstOutput, StandardCharsets.ISO_8859_1);
        assertTrue(firstSession.contains("autenticaci"), firstSession);
        assertTrue(firstSession.contains("ana@Vol:/user$ /user"), firstSession);
        awaitDiskReleased(dir.resolve("vol.fs"));
        assertFalse(Files.exists(dir.resolve("vol.fs.runtime")));
    }

    /**
     * Comprueba inspección distribuida y conservación del lector en EOF.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void extractedInspectionAndReaderAtEof() throws Exception {
        extractDistribution();
        String initial = launch(0,String.join("\n","format","audit.fs","Audit","1","512","privatePw","privatePw","S",
                "touch /empty","help inspectFS","inspectFS integrity","inspectFS mbr","infoFS","viewFCB /empty","exit",""));
        assertTrue(initial.contains("OSFSIMG1") && initial.contains("D01 / D02 / D03") && initial.contains("Bytes asignados"),initial);
        assertFalse(initial.contains("privatePw"));
        awaitDiskReleased(dir.resolve("audit.fs"));
        Path transcript=dir.resolve("reader.txt");
        Process reader=start(transcript,"audit.fs");
        try (OutputStream input=reader.getOutputStream()) {
            send(input,"root\nprivatePw\nless /empty\n");
            awaitOutput(transcript,"q + Enter para salir");
            String conflict=launch(0,"root\nprivatePw\nviewFilesOpen\nnote /empty\nexit\n","audit.fs");
            assertTrue(conflict.contains("READ") && conflict.contains("abierto por una sesi"),conflict);
            send(input,"q\nexit\n");
            terminatedReader(reader);
        } finally {
            if(reader.isAlive()) { reader.destroyForcibly(); terminatedReader(reader); }
        }
        awaitDiskReleased(dir.resolve("audit.fs"));
        String write=launch(0,"root\nprivatePw\nnote /empty\nOK\n:x\nS\ncat /empty\nexit\n","audit.fs");
        assertTrue(write.contains("Guardado: /empty") && write.contains("OK"),write);
        awaitDiskReleased(dir.resolve("audit.fs"));
    }

    /**
     * Espera la salida del lector de prueba.
     *
     * @param reader proceso lector cuya terminación se comprueba
     * @throws InterruptedException si se interrumpe la espera
     */
    private static void terminatedReader(Process reader) throws InterruptedException {
        assertTrue(reader.waitFor(30,TimeUnit.SECONDS));
    }

    /**
     * Extrae la Thin Distribution.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
    private void extractDistribution() throws IOException {
        Set<String> allowed = new HashSet<>(Set.of("myFileSystem.class", "README.md", "setup.ps1", "LICENSE-JLine.txt",
                "lib/jline-terminal-3.30.6.jar", "lib/jline-terminal-ffm-3.30.6.jar", "lib/jline-native-3.30.6.jar",
                "lib/jline-reader-3.30.6.jar"));
        Path classes = Path.of("target/classes");
        try (var files = Files.walk(classes.resolve("io/github/rajami1205/filesystem"))) {
            files.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".class"))
                    .map(p -> classes.relativize(p).toString().replace(File.separatorChar, '/'))
                    .forEach(allowed::add);
        }
        try (ZipFile zip = new ZipFile("target/filesystem.zip")) {
            var entries = zip.stream().filter(e -> !e.isDirectory()).toList();
            assertEquals(allowed, entries.stream().map(e -> e.getName()).collect(java.util.stream.Collectors.toSet()));
            for (var entry : entries) {
                Path destination = dir.resolve(entry.getName());
                Files.createDirectories(destination.getParent());
                try (var input = zip.getInputStream(entry)) {
                    Files.copy(input, destination);
                }
            }
        }
    }

    /**
     * Inicia la JVM del launcher para el escenario. Inicia el launcher con sólo el Classpath
     * distribuido y reúne stdout y stderr en un archivo.
     *
     * @param output destino de la salida del proceso
     * @param args argumentos de la llamada
     * @return proceso hijo
     * @throws IOException si falla la operación de entrada o salida
     */
    private Process start(Path output, String... args) throws IOException {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "myFileSystem"));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true);
        builder.environment().put("CLASSPATH", "." + File.pathSeparator + "lib/*");
        return builder.redirectOutput(output.toFile()).start();
    }

    /**
     * Ejecuta el launcher y verifica su salida. Ejecuta el launcher con stdin programada, la cierra
     * al terminar y devuelve la salida combinada.
     *
     * @param expectedExit código de salida esperado
     * @param input entrada que se suministra
     * @param args argumentos de la llamada
     * @return salida combinada del launcher
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    private String launch(int expectedExit, String input, String... args) throws Exception {
        Path output = dir.resolve("launch.txt");
        Process process = start(output, args);
        try {
            try (OutputStream stdin = process.getOutputStream()) {
                send(stdin, input);
            }
            assertTrue(process.waitFor(60, TimeUnit.SECONDS));
            String text = Files.readString(output, StandardCharsets.ISO_8859_1);
            assertEquals(expectedExit, process.exitValue(), text);
            return text;
        } finally {
            process.destroyForcibly();
        }
    }

    /**
     * Envía la entrada al proceso.
     *
     * @param stdin entrada estándar del proceso
     * @param text texto que se procesa
     * @throws IOException si falla la operación de entrada o salida
     */
    private static void send(OutputStream stdin, String text) throws IOException {
        stdin.write(text.getBytes(StandardCharsets.UTF_8));
        stdin.flush();
    }

    /**
     * Espera el texto esperado en la salida.
     *
     * @param output destino de la salida del proceso
     * @param expected valor esperado
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    private static void awaitOutput(Path output, String expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            if (Files.readString(output, StandardCharsets.ISO_8859_1).contains(expected)) return;
            Thread.sleep(50);
        }
        fail("Missing output: " + expected + "\n" + Files.readString(output, StandardCharsets.ISO_8859_1));
    }

    /**
     * Espera la liberación del FileLock. Tras la última Session, un FileLock disponible demuestra que
     * el propietario liberó la imagen.
     *
     * @param disk imagen del Virtual Disk
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    private static void awaitDiskReleased(Path disk) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            try (var channel = FileChannel.open(disk, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                FileLock lock = channel.tryLock();
                if (lock != null) {
                    lock.release();
                    return;
                }
            }
            Thread.sleep(50);
        }
        fail("Disk still owned: " + disk);
    }

    /** Verifica independencia bidireccional de los paquetes compilados. */
    @Test void compiledPackagesRemainIndependent() {
        var writer = new java.io.StringWriter();
        var printer = new java.io.PrintWriter(writer);
        var tool = java.util.spi.ToolProvider.findFirst("jdeps").orElseThrow();
        assertEquals(0, tool.run(printer, printer, "-verbose:class", "-filter:none", "target/classes"), writer::toString);
        String fs = "io.github.rajami1205.filesystem.";
        String legacy = "io.github.rajami1205.osimulator.";
        boolean delegated = false;
        for (String line : writer.toString().lines().toList()) {
            String[] edge = line.strip().split("\\s+->\\s+", 2);
            if (edge.length != 2) continue;
            boolean fromFs = edge[0].startsWith(fs) || edge[0].equals("myFileSystem");
            assertFalse(fromFs && (edge[1].startsWith(legacy) || edge[1].startsWith("javafx.")), line);
            assertFalse(edge[0].startsWith(legacy) && (edge[1].startsWith(fs) || edge[1].startsWith("myFileSystem ")), line);
            delegated |= edge[0].equals("myFileSystem") && edge[1].startsWith(fs);
        }
        assertTrue(delegated, "Expected compiled launcher dependency");
    }
}
