/*
 * Prueba formato, autenticación, DAC y operaciones de jerarquía contra imágenes reales y comprueba
 * su persistencia y atomicidad.
 */
package io.github.rajami1205.filesystem.application;

import io.github.rajami1205.filesystem.infrastructure.disk.VirtualDisk;
import io.github.rajami1205.filesystem.infrastructure.disk.IdentityCodec;
import io.github.rajami1205.filesystem.infrastructure.disk.DirectoryCodec;
import io.github.rajami1205.filesystem.model.identity.Identity.User;
import io.github.rajami1205.filesystem.model.disk.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static io.github.rajami1205.filesystem.application.IndexedStorage.Step.*;

class OperationalFileSystemTest {
    @TempDir Path dir;
    final DiskGeometry g = new DiskGeometry(1 << 20, 512);
    final char[] pass = "sample secret 42!".toCharArray();
    final char[] next = "next account secret".toCharArray();
    /**
     * Resuelve la ruta de la imagen de prueba.
     *
     * @return ruta del archivo
     */
    Path path() { return dir.resolve("volume.fs"); }

    /**
     * Formatea el volumen de prueba.
     *
     * @return File System abierto
     * @throws IOException si falla la operación de entrada o salida
     */
    OperationalFileSystem format() throws IOException {
        return OperationalFileSystem.format(path(), g, "vol", pass, pass);
    }

    /**
     * Comprueba persistencia del bootstrap y la gestión de identidades.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void bootstrapAndManagementAcrossReopen() throws Exception {
        OperationalFileSystem.Actor oldRoot;
        int home;
        try (var fs = format()) {
            assertThrows(SecurityException.class, () -> fs.list(null, 0, "/"));
            oldRoot = fs.authenticate("root", pass);
            assertEquals(List.of(new DirectoryEntry(1,"root"), new DirectoryEntry(2,"user")), fs.list(oldRoot,0,"/"));
            assertEquals(2, fs.createGroup(oldRoot, "engineering").gid());
            assertThrows(IllegalArgumentException.class, () -> fs.createGroup(oldRoot, "engineering"));
            assertThrows(IllegalArgumentException.class, () -> fs.createUser(oldRoot, "x", "X", "root", pass, pass));
            assertThrows(IllegalArgumentException.class, () -> fs.createUser(oldRoot, "x", "X", "absent", pass, pass));
            var alice = fs.createUser(oldRoot, "engineering", " É ", "engineering", pass, pass);
            assertEquals(1, alice.uid());
            assertEquals(2, alice.gid());
            home = alice.home();
            assertThrows(IllegalArgumentException.class, () -> fs.createUser(oldRoot, alice.name(), "A", null, pass, pass));
            var actor = fs.authenticate(alice.name(), pass);
            assertThrows(SecurityException.class, () -> fs.createGroup(actor, "bad"));
            assertThrows(SecurityException.class, () -> fs.createUser(actor, "bad", "Bad", null, pass, pass));
            assertThrows(SecurityException.class, () -> fs.changePassword(actor, "root", pass, next, next));
            assertThrows(SecurityException.class, () -> fs.changePassword(actor, alice.name(), next, next, next));
            assertThrows(SecurityException.class, () -> fs.changePassword(oldRoot, "root", next, next, next));
            fs.changePassword(actor, alice.name(), pass, next, next);
            var wrong = assertThrows(SecurityException.class, () -> fs.authenticate(alice.name(), pass));
            assertEquals(wrong.getMessage(), assertThrows(SecurityException.class, () -> fs.authenticate("missing", pass)).getMessage());
            fs.authenticate(alice.name(), next);
            fs.changePassword(oldRoot, alice.name(), null, pass, pass);
            fs.authenticate(alice.name(), pass);
            fs.create(oldRoot, 0, "/user/conflict", Fcb.Type.DIRECTORY);
            assertThrows(IllegalArgumentException.class, () -> fs.createUser(oldRoot, "conflict", "X", null, pass, pass));
            assertThrows(SecurityException.class, () -> fs.authenticate("conflict", pass));
            assertEquals(2, fs.createUser(oldRoot, "bob", " É ", null, pass, pass).uid());
            var file = fs.create(actor, home, "hello", Fcb.Type.FILE);
            assertEquals(060, file.mode());
            fs.write(actor, home, "hello", new byte[]{1,2,3});
            assertArrayEquals(new byte[]{2,3}, fs.read(actor, home, "hello", 1, 2));
            assertThrows(SecurityException.class, () -> fs.list(fs.authenticate("bob", pass), 0, "/user/engineering"));
            assertThrows(IOException.class, () -> OperationalFileSystem.mount(path()));
        }
        assertEquals(g.diskBytes(), Files.size(path()));
        assertFalse(new String(Files.readAllBytes(path()), StandardCharsets.ISO_8859_1).contains("sample secret 42!"));
        try (var disk = VirtualDisk.open(path())) {
            assertTrue(disk.formatted());
            var u = IdentityCodec.user(g, disk.readBlock(g.userStart()), 1);
            assertEquals(" É ", u.fullName());
            assertEquals(home, u.home());
        }
        try (var fs = OperationalFileSystem.mount(path())) {
            assertThrows(SecurityException.class, () -> fs.list(oldRoot, 0, "/"));
            assertArrayEquals(new byte[]{1,2,3}, fs.read(fs.authenticate("engineering",pass),home,"hello",0,3));
        }
    }

    /**
     * Verifica rechazo de formatos inválidos y rutas existentes.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void invalidFormatAndExistingPaths() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> OperationalFileSystem.format(path(),g,"vol",pass,next));
        assertThrows(IllegalArgumentException.class, () -> OperationalFileSystem.format(path(),g,"é".repeat(33),pass,pass));
        assertFalse(Files.exists(path()));
        try (var disk = VirtualDisk.create(path(),g,"incomplete")) { assertFalse(disk.formatted()); }
        byte[] before = Files.readAllBytes(path());
        assertThrows(IllegalArgumentException.class, () -> OperationalFileSystem.mount(path()));
        assertThrows(FileAlreadyExistsException.class, this::format);
        assertArrayEquals(before, Files.readAllBytes(path()));
    }

    /**
     * Comprueba que un montaje rechazado conserva la imagen corrupta.
     *
     * @param defect defecto aislado por el escenario
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @ParameterizedTest
    @ValueSource(strings={"algorithm","iterations","duplicateUser","duplicateGroup","missingGroup","badOwner",
            "badGroup","homeSlot","sharedHome","homeOwner","homeLocation","systemGroup","rootGroupName"})
    void corruptOperationalImageRemainsUntouched(String defect) throws Exception {
        int ordinaryFile = -1;
        try (var fs = format()) {
            var root = fs.authenticate("root", pass);
            fs.createUser(root, "test", "Test", null, pass, pass);
            fs.createGroup(root, "team");
            if (defect.equals("badOwner")) ordinaryFile = fs.create(root, 0, "/ordinary", Fcb.Type.FILE).id();
        }
        if (defect.equals("homeLocation")) {
            try (var store = IndexedStorage.open(path())) {
                store.replace(2, DirectoryCodec.encode(
                        List.of(new DirectoryEntry(3, "elsewhere")), g));
            }
        } else {
            try (var disk = VirtualDisk.open(path())) {
                int id = switch (defect) {
                    case "algorithm","iterations","duplicateUser","missingGroup","homeSlot","sharedHome" -> g.userStart();
                    case "duplicateGroup","rootGroupName" -> g.groupStart();
                    case "badOwner" -> g.fcbStart() + ordinaryFile * DiskGeometry.FCB_BYTES / g.blockSize();
                    default -> g.fcbStart();
                };
                byte[] page = disk.readBlock(id);
                var b = ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN);
                switch (defect) {
                    case "algorithm" -> b.put(257, (byte) 2);
                    case "iterations" -> b.putInt(256 + 16, Integer.MAX_VALUE);
                    case "duplicateUser" -> b.put(256 + 24, "root".getBytes(StandardCharsets.US_ASCII));
                    case "duplicateGroup" -> b.put(256 + 12, "root".getBytes(StandardCharsets.US_ASCII));
                    case "rootGroupName" -> b.put(12, "boot".getBytes(StandardCharsets.US_ASCII));
                    case "missingGroup" -> b.putInt(256 + 8, 63);
                    case "homeSlot" -> b.putInt(256 + 12, 99);
                    case "sharedHome" -> b.putInt(256 + 12, 1);
                    case "badOwner" -> b.putInt(ordinaryFile * DiskGeometry.FCB_BYTES % g.blockSize() + 8, 127);
                    case "badGroup" -> b.putInt(384 + 12, 63);
                    case "homeOwner" -> b.putInt(384 + 8, 0);
                    case "systemGroup" -> b.putInt(128 + 12, 1);
                    default -> throw new AssertionError(defect);
                }
                disk.writeBlock(id, page);
            }
        }
        byte[] before = Files.readAllBytes(path());
        try (var storage = IndexedStorage.open(path())) { storage.inspectHierarchy(); }
        var rejection = assertThrows(IllegalArgumentException.class, () -> OperationalFileSystem.mount(path()));
        if (defect.equals("badOwner")) assertEquals("Inactive FCB owner or group", rejection.getMessage());
        // Cada fixture altera sólo un dato entre nombre, HOME y pertenencia para aislar el rechazo.
        if (defect.equals("duplicateUser") || defect.equals("sharedHome"))
            assertEquals("Invalid user membership, name or HOME", rejection.getMessage());
        assertArrayEquals(before, Files.readAllBytes(path()));
    }

    /**
     * Verifica que agotar las tablas conserva la atomicidad de altas.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void tableCapacityHasNoPartialAccountOrGroup() throws Exception {
        try (var fs = format()) {
            var root = fs.authenticate("root",pass);
            for (int gid = 2; gid < 64; gid++) assertEquals(gid, fs.createGroup(root,"g" + gid).gid());
        }
        // Las cuentas ordinarias tienen HOMEs distintos y reutilizan la credencial binaria aprobada
        // para evitar 127 derivaciones redundantes de 600000 iteraciones.
        try (var storage = IndexedStorage.open(path())) {
            for (int uid = 1; uid < 128; uid++)
                assertEquals(uid + 2, storage.linkChild(2,"u" + uid,Fcb.Type.DIRECTORY,070,uid,1,new byte[0]).id());
        }
        try (var disk = VirtualDisk.open(path());
             var credential = IdentityCodec.credential(g,disk.readBlock(g.userStart()),0)) {
            for (int uid = 1; uid < 128; uid++) {
                int pageId = IdentityCodec.Table.USERS.block(g,uid);
                byte[] page = disk.readBlock(pageId);
                IdentityCodec.writeUser(g,page,new User(
                        uid,1,uid+2,"u" + uid,"User",0),credential);
                disk.writeBlock(pageId,page);
            }
        }
        byte[] before = Files.readAllBytes(path());
        try (var fs = OperationalFileSystem.mount(path())) {
            var root = fs.authenticate("root",pass);
            assertThrows(IllegalArgumentException.class, () -> fs.createGroup(root,"more"));
            assertThrows(IllegalArgumentException.class, () -> fs.createUser(root,"extra","Extra",null,pass,pass));
            assertEquals(127,fs.list(root,0,"/user").size());
        }
        assertArrayEquals(before,Files.readAllBytes(path()));
    }

    /**
     * Comprueba el límite de staging y los timestamps atómicos del HOME.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void operationalWriteHonorsBudgetAndAtomicHomeTimestamps() throws Exception {
        var geometry = new DiskGeometry(32L << 20,4096);
        long created;
        int home;
        try (var fs = OperationalFileSystem.format(path(),geometry,"budget",pass,pass)) {
            var root = fs.authenticate("root",pass);
            var u = fs.createUser(root,"member","Member",null,pass,pass);
            created = u.created();
            home = u.home();
            fs.create(root,0,"/test",Fcb.Type.FILE);
            assertThrows(IllegalArgumentException.class, () -> fs.write(root,0,"/test",new byte[17 << 20]));
            assertArrayEquals(new byte[0],fs.read(root,0,"/test",0,0));
            fs.changePassword(root,"member",null,next,next);
        }
        try (var store = IndexedStorage.open(path())) {
            assertEquals(created,store.record(home).created());
            assertEquals(created,store.record(home).modified());
            assertEquals(created,store.record(2).modified());
        }
        try (var disk = VirtualDisk.open(path())) {
            assertEquals(created, IdentityCodec.user(geometry,disk.readBlock(geometry.userStart()),1).created());
        }
    }

    /**
     * Verifica el estado residual tras fallos en las fases de formato.
     *
     * @param phase fase en la que se inyecta el fallo
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @ParameterizedTest
    @ValueSource(strings={"bootstrapWrite","bootstrapFlush","bootstrapRestoreFlush","validation","publishWrite","publishFlush","restore","restoreFlush"})
    void formatFailurePhases(String phase) throws Exception {
        var primary = new IOException("Injected format failure");
        var secondary = new IOException("Injected restoration failure");
        boolean[] bootstrapped = {false};
        int[] writes = {0};
        var failure = assertThrows(IOException.class, () -> OperationalFileSystem.format(path(),g,"vol",pass,pass,step -> {
            if (step == BOOTSTRAP_PERSISTED) {
                bootstrapped[0] = true;
                if (phase.equals("validation")) throw primary;
            }
            if (!bootstrapped[0]) {
                if (step == WRITE && ++writes[0] == 3 && phase.equals("bootstrapWrite")) throw primary;
                if (step == FLUSH && (phase.equals("bootstrapFlush") || phase.equals("bootstrapRestoreFlush"))) throw primary;
                if (step == RESTORE_FLUSH && phase.equals("bootstrapRestoreFlush")) throw secondary;
            } else {
                if (step == WRITE && phase.equals("publishWrite")) throw primary;
                if (step == FLUSH && (phase.equals("publishFlush") || phase.startsWith("restore"))) throw primary;
                if (step == RESTORE && phase.equals("restore") || step == RESTORE_FLUSH && phase.equals("restoreFlush"))
                    throw secondary;
            }
        }));
        assertSame(primary, failure);
        assertTrue(Files.exists(path()));
        if (phase.equals("bootstrapRestoreFlush")) {
            assertFalse(bootstrapped[0]);
            var suppressed = primary.getSuppressed();
            assertEquals(2, suppressed.length);
            assertSame(secondary, suppressed[0]);
            assertEquals("Persisted bootstrap content indeterminate; format status remains INCOMPLETE", suppressed[1].getMessage());
            assertEquals("FAULTED", suppressed[1].getCause().getMessage());
            try (var disk = VirtualDisk.open(path())) { assertFalse(disk.formatted()); }
        } else if (phase.startsWith("restore")) {
            assertTrue(List.of(primary.getSuppressed()).contains(secondary));
            assertTrue(Arrays.stream(primary.getSuppressed()).anyMatch(e -> e.getMessage().contains("indeterminate")));
        } else {
            try (var disk = VirtualDisk.open(path())) {
                assertFalse(disk.formatted());
                assertEquals(bootstrapped[0], IdentityCodec.group(g,disk.readBlock(g.groupStart()),0) != null);
            }
            assertThrows(IllegalArgumentException.class, () -> OperationalFileSystem.mount(path()));
        }
        assertThrows(FileAlreadyExistsException.class, this::format);
    }

    /**
     * Comprueba Rollback conjunto del usuario y su HOME.
     *
     * @param fault indica si la parada se debe a un fallo
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @ParameterizedTest
    @ValueSource(booleans={false,true})
    void userAndHomeRollback(boolean fault) throws Exception {
        try (var ignored = format()) { }
        byte[] before = Files.readAllBytes(path());
        var primary = new IOException("commit");
        var secondary = new IOException("rollback");
        try (var fs = OperationalFileSystem.mount(path(), step -> {
            if (step == FLUSH) throw primary;
            if (fault && step == RESTORE_FLUSH) throw secondary;
        })) {
            var root = fs.authenticate("root",pass);
            assertSame(primary, assertThrows(IOException.class, () -> fs.createUser(root,"newuser","Person",null,pass,pass)));
            if (fault) {
                assertSame(secondary, primary.getSuppressed()[0]);
                assertThrows(IllegalStateException.class, () -> fs.list(root,0,"/"));
                assertThrows(IOException.class, () -> OperationalFileSystem.mount(path()));
            } else {
                assertTrue(fs.list(root,0,"/user").isEmpty());
                assertThrows(SecurityException.class, () -> fs.authenticate("newuser",pass));
            }
        }
        assertArrayEquals(before, Files.readAllBytes(path()));
    }

    /**
     * Verifica rechazo de autenticaciones obsoletas y Actors ajenos.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void staleAuthenticationAndForeignAuthorities() throws Exception {
        try (var ignored = format()) { }
        var paused = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var armed = new AtomicBoolean();
        try (var fs = OperationalFileSystem.mount(path(), step -> {
            if (step == CREDENTIAL_SNAPSHOT && armed.compareAndSet(true,false)) {
                paused.countDown();
                try {
                    if (!resume.await(15, TimeUnit.SECONDS)) throw new IOException("Timed out awaiting replacement");
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
            }
        }); var other = OperationalFileSystem.format(dir.resolve("another.fs"),g,"other",pass,pass);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var root = fs.authenticate("root",pass);
            assertThrows(SecurityException.class, () -> other.list(root,0,"/"));
            armed.set(true);
            var pending = executor.submit(() -> fs.authenticate("root",pass));
            try {
                assertTrue(paused.await(10,TimeUnit.SECONDS));
                fs.changePassword(root,"root",pass,next,next);
            } finally { resume.countDown(); }
            var failure = assertThrows(ExecutionException.class, () -> pending.get(10,TimeUnit.SECONDS));
            assertInstanceOf(SecurityException.class, failure.getCause());
            fs.authenticate("root",next);
            assertEquals(2,fs.list(root,0,"/").size());
        }
    }

    /**
     * Comprueba cambios autorizados de atributos y permisos en ancestros.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void mutableModesGroupsAndAncestorTraversal() throws Exception {
        int home;
        try (var fs = format()) {
            var root = fs.authenticate("root",pass);
            fs.createGroup(root,"team");
            home = fs.createUser(root,"u","User",null,pass,pass).home();
        }
        try (var disk = VirtualDisk.open(path())) {
            byte[] table = disk.readBlock(g.fcbStart());
            ByteBuffer b = ByteBuffer.wrap(table).order(ByteOrder.LITTLE_ENDIAN);
            b.putShort(2,(short)055); // El modo modificado de root aún permite listar.
            b.putShort(2 * 128 + 2,(short)070); // Revoca el recorrido de /user para usuarios ordinarios.
            b.putInt(home * 128 + 12,2);
            disk.writeBlock(g.fcbStart(),table);
        }
        byte[] before = Files.readAllBytes(path());
        try (var fs = OperationalFileSystem.mount(path())) {
            var u = fs.authenticate("u",pass);
            for (String p : List.of(".", "..", "./x", "../absent"))
                assertThrows(SecurityException.class, () -> fs.list(u,home,p));
            assertThrows(SecurityException.class, () -> fs.list(u,0,"/user/missing/../x"));
            assertThrows(SecurityException.class, () -> fs.create(u,0,"/blocked",Fcb.Type.FILE));
            assertEquals(2, fs.list(u,home,"/").size());
        }
        assertArrayEquals(before, Files.readAllBytes(path()));
    }

    /**
     * Distingue autorización del recorrido y acceso final.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void authorizedTraversalAndFinalAccessAreSeparate() throws Exception {
        int file;
        try (var fs = format()) {
            var root = fs.authenticate("root",pass);
            fs.createUser(root,"u","User",null,pass,pass);
            file = fs.create(root,0,"/shared",Fcb.Type.FILE).id();
            fs.write(root,0,"/shared",new byte[]{42});
        }
        try (var disk = VirtualDisk.open(path())) {
            int address = file * DiskGeometry.FCB_BYTES;
            int block = g.fcbStart() + address / g.blockSize();
            byte[] page = disk.readBlock(block);
            var b = ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN);
            int offset = address % g.blockSize();
            b.putInt(offset + 12,1).putShort(offset + 2,(short)064);
            disk.writeBlock(block,page);
        }
        byte[] before = Files.readAllBytes(path());
        var fs = OperationalFileSystem.mount(path());
        OperationalFileSystem.Actor u;
        try (fs) {
            u = fs.authenticate("u",pass);
            assertArrayEquals(new byte[]{42},fs.read(u,0,"/shared",0,1));
            assertThrows(SecurityException.class, () -> fs.write(u,0,"/shared",new byte[]{99}));
            assertThrows(SecurityException.class, () -> fs.create(u,0,"/new",Fcb.Type.FILE));
        }
        assertThrows(IllegalStateException.class, () -> fs.list(u,0,"/"));
        assertArrayEquals(before,Files.readAllBytes(path()));
    }

    // FS-F08 — Operaciones sobre recursos.

    /**
     * Obtiene nombres de los resultados del listado.
     *
     * @param items filas ordenadas
     * @return textos en orden
     */
    static List<String> names(List<OperationalFileSystem.Listed> items) {
        return items.stream().map(item -> "  ".repeat(item.depth()) + item.name() + (item.denied() ? " !" : "")).toList();
    }

    /**
     * Obtiene el identificador del recurso.
     *
     * @param fs File System montado
     * @param actor identidad autenticada del solicitante
     * @param path ruta virtual del recurso
     * @return el identificador del recurso
     * @throws IOException si falla la operación de entrada o salida
     */
    static int id(OperationalFileSystem fs, OperationalFileSystem.Actor actor, String path) throws IOException {
        return fs.listing(actor, 0, path, false).getFirst().fcb().id();
    }

    /**
     * Comprueba autorización, atomicidad y persistencia de operaciones sobre recursos.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void resourceOperationsAreAuthorizedAtomicAndPersistent() throws Exception {
        var none = OperationalFileSystem.InUse.NONE;
        int home;
        try (var fs = format()) {
            var root = fs.authenticate("root", pass);
            home = fs.createUser(root, "alice", "Alice", null, pass, pass).home();
            fs.createUser(root, "bob", "Bob", null, pass, pass);
            var alice = fs.authenticate("alice", pass);
            var bob = fs.authenticate("bob", pass);

            // mkdir aplica todo el lote o nada. Las rutas posteriores pueden usar sus directorios anteriores.
            fs.makeDirectories(alice, home, List.of("docs", "docs/old", "src"));
            assertThrows(DirectoryHierarchy.AlreadyExists.class, () -> fs.makeDirectories(alice, home, List.of("new", "docs")));
            assertThrows(DirectoryHierarchy.AlreadyExists.class, () -> fs.makeDirectories(alice, home, List.of("x", "x")));
            assertThrows(DirectoryHierarchy.MissingEntry.class, () -> fs.makeDirectories(alice, home, List.of("y", "missing/z")));
            assertThrows(DirectoryHierarchy.MissingEntry.class, () -> fs.listing(alice, home, "new", false));
            assertThrows(DirectoryHierarchy.MissingEntry.class, () -> fs.listing(alice, home, "y", false));
            assertThrows(SecurityException.class, () -> fs.makeDirectories(bob, 0, List.of("/user/alice/intruder")));
            var docs = fs.listing(alice, home, ".", false).getFirst().fcb();
            assertEquals(070, docs.mode());
            assertEquals(1, docs.owner());

            // touch conserva los archivos existentes. El listado ordena por directorio y después por nombre.
            fs.create(alice, home, "docs/b.txt", Fcb.Type.FILE);
            fs.create(alice, home, "docs/a.txt", Fcb.Type.FILE);
            assertThrows(DirectoryHierarchy.AlreadyExists.class, () -> fs.create(alice, home, "docs/a.txt", Fcb.Type.FILE));
            assertEquals(List.of("old", "a.txt", "b.txt"), names(fs.listing(alice, home, "docs", false)));
            assertEquals(List.of("docs", "  old", "  a.txt", "  b.txt", "src"), names(fs.listing(alice, home, ".", true)));
            assertEquals(List.of("docs/a.txt"), names(fs.listing(alice, home, "docs/a.txt", false)));
            assertThrows(SecurityException.class, () -> fs.listing(bob, 0, "/user/alice", false));
            assertEquals(List.of("alice !", "bob"), names(fs.listing(bob, 0, "/user", true)));

            // whereis compara el nombre exacto, ordena las rutas y sólo cuenta los subárboles inaccesibles.
            fs.create(alice, home, "src/a.txt", Fcb.Type.FILE);
            var found = fs.whereis(alice, home, "a.txt", ".");
            assertEquals(List.of("/user/alice/docs/a.txt", "/user/alice/src/a.txt"), found.paths());
            assertEquals(0, found.skipped());
            var hidden = fs.whereis(bob, 0, "a.txt", "/");
            assertEquals(List.of(), hidden.paths());
            assertEquals(2, hidden.skipped()); // /root y /user/alice.
            assertThrows(IllegalArgumentException.class, () -> fs.whereis(alice, home, "a/b", "."));

            // mv renombra o mueve a un directorio existente sin sobrescribir ni mover dentro de sí mismo.
            int moved = id(fs, alice, "/user/alice/docs/b.txt");
            fs.move(alice, home, "docs/b.txt", "src");
            fs.move(alice, home, "src/b.txt", "src/c.txt");
            assertEquals(moved, id(fs, alice, "/user/alice/src/c.txt"));
            assertThrows(DirectoryHierarchy.AlreadyExists.class, () -> fs.move(alice, home, "src/c.txt", "src/a.txt"));
            assertThrows(IllegalArgumentException.class, () -> fs.move(alice, home, "docs", "docs/old/inner"));
            assertThrows(IllegalArgumentException.class, () -> fs.move(alice, home, "docs", "docs"));
            assertThrows(DirectoryHierarchy.MissingEntry.class, () -> fs.move(alice, home, "docs", "missing/x"));
            assertThrows(OperationalFileSystem.ProtectedResource.class, () -> fs.move(root, 0, "/user/alice", "/user/other"));
            assertThrows(OperationalFileSystem.ProtectedResource.class, () -> fs.move(root, 0, "/root", "/r"));
            assertThrows(SecurityException.class, () -> fs.move(bob, 0, "/user/alice/src", "/user/bob/src"));

            // rm comprueba protección, handles, CWD y directorios vacíos antes de escribir.
            int old = fs.listing(alice, home, "docs", false).getFirst().fcb().id();
            int open = id(fs, alice, "/user/alice/docs/a.txt");
            assertThrows(DirectoryHierarchy.NotEmpty.class, () -> fs.remove(alice, home, "docs", false, none));
            assertThrows(OperationalFileSystem.ProtectedResource.class, () -> fs.remove(root, 0, "/user/alice", true, none));
            assertThrows(OperationalFileSystem.ProtectedResource.class, () -> fs.remove(root, 0, "/user", true, none));
            assertThrows(OperationalFileSystem.DirectoryInUse.class,
                    () -> fs.remove(alice, home, "docs", true, new OperationalFileSystem.InUse(Set.of(), Set.of(old))));
            assertThrows(OperationalFileSystem.ResourceOpen.class,
                    () -> fs.remove(alice, home, "docs", true, new OperationalFileSystem.InUse(Set.of(open), Set.of())));
            assertThrows(SecurityException.class, () -> fs.remove(bob, 0, "/user/alice/src/a.txt", false, none));
            assertThrows(DirectoryHierarchy.MissingEntry.class, () -> fs.remove(alice, home, "src/*.md", false, none));
            assertEquals(List.of("docs", "  old", "  a.txt", "src", "  a.txt", "  c.txt"), names(fs.listing(alice, home, ".", true)));

            fs.remove(alice, home, "src/?.txt", false, none);
            assertEquals(List.of(), fs.listing(alice, home, "src", false));
            fs.remove(alice, home, "docs", true, none);
        }
        try (var fs = OperationalFileSystem.mount(path())) {
            var alice = fs.authenticate("alice", pass);
            assertEquals(List.of("src"), names(fs.listing(alice, home, ".", true)));
        }
    }

    /** Verifica expansión de glob sobre nombres completos respetando mayúsculas. */
    @Test void globMatchesWholeNamesCaseSensitively() {
        var glob = OperationalFileSystem.globPattern("a*.T?t");
        assertTrue(glob.matcher("a.Txt").matches());
        assertTrue(glob.matcher("abc.T😀t").matches());
        assertFalse(glob.matcher("a.txt").matches());
        assertFalse(glob.matcher("xa.Txt").matches());
        assertTrue(OperationalFileSystem.globPattern("[x](y)+").matcher("[x](y)+").matches());
    }

    /**
     * Comprueba la restauración byte por byte de eliminaciones y movimientos fallidos.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void failedRemovalAndMoveRestoreEveryByte() throws Exception {
        try (var fs = format()) {
            var root = fs.authenticate("root", pass);
            fs.makeDirectories(root, 0, List.of("/a", "/a/b", "/a/b/c"));
            fs.create(root, 0, "/a/b/f", Fcb.Type.FILE);
            fs.write(root, 0, "/a/b/f", new byte[2000]);
        }
        byte[] before = Files.readAllBytes(path());
        var failing = new AtomicBoolean(true);
        try (var fs = OperationalFileSystem.mount(path(), step -> {
            if (step == FLUSH && failing.get()) throw new IOException("flush");
        })) {
            var root = fs.authenticate("root", pass);
            assertThrows(IOException.class, () -> fs.remove(root, 0, "/a", true, OperationalFileSystem.InUse.NONE));
            assertThrows(IOException.class, () -> fs.move(root, 0, "/a/b", "/moved"));
            assertThrows(IOException.class, () -> fs.makeDirectories(root, 0, List.of("/n1", "/n2")));
            assertThrows(IOException.class, () -> fs.link(root, 0, "/a/b/f", "/l"));
            assertThrows(IOException.class, () -> fs.changeMode(root, 0, 077, "/a/b/f"));
            assertThrows(IOException.class, () -> fs.changeOwner(root, 0, "root", "/a", true));
            failing.set(false);
            assertEquals(List.of("b", "  c", "  f"), names(fs.listing(root, 0, "/a", true)));
        }
        assertArrayEquals(before, Files.readAllBytes(path()));
        try (var fs = OperationalFileSystem.mount(path())) {
            var root = fs.authenticate("root", pass);
            fs.move(root, 0, "/a/b", "/moved");
            fs.remove(root, 0, "/moved", true, OperationalFileSystem.InUse.NONE);
            assertEquals(List.of("a", "root", "user"), names(fs.listing(root, 0, "/", false)));
        }
        // El nuevo montaje valida la asignación y la jerarquía, incluidos bloques y FCB huérfanos.
        try (var fs = OperationalFileSystem.mount(path())) {
            assertEquals(List.of(), fs.listing(fs.authenticate("root", pass), 0, "/a", false));
        }
    }

    // FS-F09 — Links y permisos.

    /**
     * Busca la entrada requerida por el escenario. Localiza la fila de un recurso en el listado de su
     * padre.
     *
     * @param fs File System montado
     * @param actor identidad autenticada del solicitante
     * @param path ruta virtual del recurso
     * @return fila del listado
     * @throws IOException si falla la operación de entrada o salida
     */
    static OperationalFileSystem.Listed entry(OperationalFileSystem fs, OperationalFileSystem.Actor actor, String path)
            throws IOException {
        int slash = path.lastIndexOf('/');
        String parent = slash == 0 ? "/" : path.substring(0, slash);
        String name = path.substring(slash + 1);
        return fs.listing(actor, 0, parent, false).stream()
                .filter(item -> item.name().equals(name))
                .findFirst()
                .orElseThrow();
    }

    /**
     * Verifica permisos, atomicidad y persistencia de links y atributos.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void linksAndPermissionsAreAuthorizedAtomicAndPersistent() throws Exception {
        byte[] content = "hola".getBytes(StandardCharsets.UTF_8);
        var none = OperationalFileSystem.InUse.NONE;
        try (var fs = format()) {
            var root = fs.authenticate("root", pass);
            fs.createGroup(root, "dev");
            int home = fs.createUser(root, "alice", "Alice", null, pass, pass).home();
            fs.createUser(root, "bob", "Bob", null, pass, pass);
            fs.createUser(root, "carol", "Carol", "dev", pass, pass);
            var alice = fs.authenticate("alice", pass);
            var bob = fs.authenticate("bob", pass);
            var carol = fs.authenticate("carol", pass);
            fs.makeDirectories(alice, home, List.of("docs"));
            fs.create(alice, home, "docs/a.txt", Fcb.Type.FILE);
            fs.write(alice, home, "docs/a.txt", content);

            // El destino relativo parte del directorio del link aunque el Actor tenga otro CWD.
            fs.link(alice, home, "a.txt", "docs/l");
            assertThrows(DirectoryHierarchy.MissingEntry.class, () -> fs.link(alice, home, "docs/a.txt", "docs/l2"));
            assertArrayEquals(content, fs.read(alice, home, "docs/l", 0, content.length));
            assertThrows(DirectoryHierarchy.InvalidType.class, () -> fs.link(alice, home, "/user/alice/docs", "x"));
            assertThrows(DirectoryHierarchy.InvalidType.class, () -> fs.link(alice, home, "docs/a.txt/", "x"));
            assertThrows(DirectoryHierarchy.AlreadyExists.class, () -> fs.link(alice, home, "a.txt", "docs/l"));
            var link = entry(fs, root, "/user/alice/docs/l");
            assertEquals(Fcb.Type.SYMBOLIC_LINK, link.fcb().type());
            assertEquals(077, link.fcb().mode());
            assertEquals("a.txt", link.target());
            assertEquals(List.of("a.txt", "l"), names(fs.listing(alice, home, "docs", false)));
            assertEquals("a.txt", fs.listing(alice, home, "docs/l", false).getFirst().target());
            assertThrows(DirectoryHierarchy.InvalidType.class, () -> fs.listing(alice, home, "docs/l/", false));
            assertThrows(DirectoryHierarchy.InvalidType.class, () -> fs.directory(alice, home, "docs/l"));

            // chmod sólo admite al propietario o root, sigue el link y usa seis bits.
            assertThrows(SecurityException.class, () -> fs.changeMode(bob, 0, 077, "/user/alice"));
            assertThrows(IllegalArgumentException.class, () -> fs.changeMode(alice, home, 0100, "docs"));
            fs.changeMode(alice, home, 075, ".");
            fs.changeMode(alice, home, 075, "docs");
            // Bob ya puede atravesar el directorio pero el modo 60 del archivo le impide crear el link.
            assertThrows(SecurityException.class, () -> fs.link(bob, 0, "/user/alice/docs/a.txt", "/user/bob/la"));
            fs.changeMode(alice, home, 064, "docs/l");
            assertEquals(064, entry(fs, root, "/user/alice/docs/a.txt").fcb().mode());
            assertEquals(077, entry(fs, root, "/user/alice/docs/l").fcb().mode());
            fs.link(bob, 0, "/user/alice/docs/a.txt", "/user/bob/la");
            assertArrayEquals(content, fs.read(bob, 0, "/user/bob/la", 0, content.length));
            // Cada resolución del link vuelve a comprobar el recorrido del destino.
            fs.changeMode(alice, home, 070, "docs");
            assertThrows(SecurityException.class, () -> fs.read(bob, 0, "/user/bob/la", 0, content.length));

            // El propietario sólo elige su grupo primario o users. Root puede elegir cualquier grupo activo.
            fs.create(carol, 0, "/user/carol/c.txt", Fcb.Type.FILE);
            assertThrows(SecurityException.class, () -> fs.changeGroup(carol, 0, "root", "/user/carol/c.txt", false));
            assertThrows(SecurityException.class, () -> fs.changeGroup(alice, home, "dev", "docs/a.txt", false));
            fs.changeGroup(carol, 0, "users", "/user/carol/c.txt", false);
            assertEquals(1, entry(fs, root, "/user/carol/c.txt").fcb().group());
            assertThrows(OperationalFileSystem.ProtectedResource.class, () -> fs.changeGroup(root, 0, "dev", "/user", false));
            assertThrows(DirectoryHierarchy.MissingEntry.class, () -> fs.changeGroup(root, 0, "nobody", "/user/alice", false));
            fs.changeGroup(root, 0, "dev", "/user/alice", false); // El grupo del HOME puede cambiar.

            // chown exige root y actúa sobre el link. Un recurso protegido invalida toda la operación.
            assertThrows(SecurityException.class, () -> fs.changeOwner(alice, home, "bob", "docs/a.txt", false));
            assertThrows(OperationalFileSystem.ProtectedResource.class, () -> fs.changeOwner(root, 0, "bob", "/user/alice", true));
            assertThrows(DirectoryHierarchy.MissingEntry.class, () -> fs.changeOwner(root, 0, "nobody", "/user/alice/docs", true));
            fs.changeOwner(root, 0, "bob", "/user/alice/docs/l", false);
            assertEquals(2, entry(fs, root, "/user/alice/docs/l").fcb().owner());
            assertEquals(1, entry(fs, root, "/user/alice/docs/a.txt").fcb().owner());

            // La comprobación previa de todo el subárbol evita cambios parciales ante un recurso ajeno.
            fs.changeGroup(root, 0, "root", "/user/alice/docs", false);
            assertThrows(SecurityException.class, () -> fs.changeGroup(alice, home, "users", "docs", true));
            assertEquals(0, entry(fs, root, "/user/alice/docs").fcb().group());
            fs.changeOwner(root, 0, "alice", "/user/alice/docs", true);
            fs.changeGroup(alice, home, "users", "docs", true);
            for (String path : List.of("/user/alice/docs", "/user/alice/docs/a.txt", "/user/alice/docs/l")) {
                assertEquals(1, entry(fs, root, path).fcb().owner());
                assertEquals(1, entry(fs, root, path).fcb().group());
            }

            // Un link roto sigue ocupando su nombre y puede listarse aunque falle su resolución.
            fs.remove(alice, home, "docs/a.txt", false, none);
            assertThrows(DirectoryHierarchy.DanglingLink.class, () -> fs.read(alice, home, "docs/l", 0, 1));
            assertThrows(DirectoryHierarchy.DanglingLink.class, () -> fs.changeMode(alice, home, 060, "docs/l"));
            fs.create(alice, home, "docs/b.txt", Fcb.Type.FILE);
            assertThrows(DirectoryHierarchy.AlreadyExists.class, () -> fs.move(alice, home, "docs/b.txt", "docs/l"));
            assertEquals(List.of("/user/alice/docs/l"), fs.whereis(alice, home, "l", ".").paths());
        }
        try (var fs = OperationalFileSystem.mount(path())) {
            var root = fs.authenticate("root", pass);
            assertEquals("a.txt", entry(fs, root, "/user/alice/docs/l").target());
            assertEquals(2, entry(fs, root, "/user/alice").fcb().group());
            assertEquals(1, entry(fs, root, "/user/alice/docs/l").fcb().owner());
        }
    }

    /**
     * Comprueba el límite de resolución y el rechazo de ciclos.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void linkChainsAreLimitedAndLoopsDetected() throws Exception {
        try (var fs = format()) {
            var root = fs.authenticate("root", pass);
            fs.create(root, 0, "/f", Fcb.Type.FILE);
            // Cada link apunta al anterior. Leer el enésimo requiere resolver toda la cadena.
            int limit = DirectoryHierarchy.MAX_LINK_RESOLUTIONS;
            fs.link(root, 0, "f", "/l1");
            for (int n = 2; n <= limit + 1; n++) fs.link(root, 0, "l" + (n - 1), "/l" + n);
            assertEquals(0, fs.read(root, 0, "/l" + limit, 0, 0).length);
            assertThrows(DirectoryHierarchy.LinkLoop.class, () -> fs.read(root, 0, "/l" + (limit + 1), 0, 0));
            assertThrows(DirectoryHierarchy.LinkLoop.class, () -> fs.link(root, 0, "l" + (limit + 1), "/extra"));
            // Reemplazar el archivo por un link al último elemento cierra el ciclo.
            fs.remove(root, 0, "/f", false, OperationalFileSystem.InUse.NONE);
            assertThrows(DirectoryHierarchy.DanglingLink.class, () -> fs.read(root, 0, "/l1", 0, 0));
            fs.move(root, 0, "/l2", "/f");
            assertThrows(DirectoryHierarchy.LinkLoop.class, () -> fs.read(root, 0, "/l1", 0, 0));
        }
    }
}
