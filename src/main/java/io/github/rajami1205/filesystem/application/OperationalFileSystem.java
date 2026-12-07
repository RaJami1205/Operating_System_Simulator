/*
 * Expone las operaciones autenticadas del File System. Combina DAC, resolución de rutas y
 * transacciones de IndexedStorage con el Actor de cada llamada.
 */
package io.github.rajami1205.filesystem.application;

import io.github.rajami1205.filesystem.infrastructure.security.Passwords;
import io.github.rajami1205.filesystem.model.disk.*;
import io.github.rajami1205.filesystem.model.identity.Credential;
import io.github.rajami1205.filesystem.model.identity.Identity;
import io.github.rajami1205.filesystem.model.identity.Identity.Group;
import io.github.rajami1205.filesystem.model.identity.Identity.User;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.locks.Lock;
import java.util.regex.Pattern;
import io.github.rajami1205.filesystem.infrastructure.disk.VirtualDisk;
import static io.github.rajami1205.filesystem.application.DirectoryHierarchy.Mode.*;

/**
 * Frontera del cliente operativo. Conserva en privado el almacenamiento exclusivo y las
 * primitivas que prescinden del Actor.
 */
public final class OperationalFileSystem implements AutoCloseable {
    private final IndexedStorage storage;

    /**
     * Vincula la autoridad de almacenamiento con el catálogo operativo.
     *
     * @param storage autoridad exclusiva de almacenamiento
     */
    private OperationalFileSystem(IndexedStorage storage) { this.storage = storage; }

    public static final class Actor {
        private final OperationalFileSystem authority;
        private final int uid;
        /**
         * Construye la identidad utilizada por las operaciones autorizadas.
         *
         * @param authority autoridad que emite el Actor
         * @param uid identificador del usuario
         */
        private Actor(OperationalFileSystem authority, int uid) { this.authority = authority; this.uid = uid; }
        /**
         * Obtiene el UID asociado al Actor.
         *
         * @return el UID asociado al Actor
         */
        public int uid() { return uid; }
    }

    /**
     * Formatea exclusivamente una imagen nueva e inicializa el árbol y las identidades.
     *
     * @param path ruta de la imagen en el host
     * @param geometry geometría validada del disco
     * @param volume nombre del volumen
     * @param password contraseña recibida
     * @param confirmation confirmación de la nueva contraseña
     * @return File System abierto
     * @throws IOException si falla la operación de entrada o salida
     */
    public static OperationalFileSystem format(Path path, DiskGeometry geometry, String volume,
                                              char[] password, char[] confirmation) throws IOException {
        return format(path, geometry, volume, password, confirmation, step -> {});
    }

    /**
     * Ejecuta las fases de formato con la coordinación suministrada.
     *
     * @param path ruta de la imagen en el host
     * @param geometry geometría validada del disco
     * @param volume nombre del volumen
     * @param password contraseña recibida
     * @param confirmation confirmación de la nueva contraseña
     * @param completion observador de los pasos físicos
     * @return File System abierto
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalStateException si el estado actual impide completar la operación
     */
    static OperationalFileSystem format(Path path, DiskGeometry geometry, String volume, char[] password,
                                        char[] confirmation, IndexedStorage.Completion completion) throws IOException {
        Objects.requireNonNull(path);
        Objects.requireNonNull(geometry);
        Objects.requireNonNull(completion);
        DirectoryEntry.utf8Length(volume, 64);
        try (Credential credential = Passwords.establish(password, confirmation)) {
            var storage = IndexedStorage.createIncomplete(path, geometry, volume, completion);
            try {
                synchronized (storage) {
                    long time = storage.now();
                    try (var tx = storage.begin()) {
                        tx.retainCredentials(1);
                        tx.group(new Group(0, "root", time));
                        tx.group(new Group(1, "users", time));
                        storage.prepareRoot(tx, time);
                        var candidate = tx.hierarchy();
                        Fcb rootHome = storage.prepareChild(tx, candidate, 0, "root", Fcb.Type.DIRECTORY,
                                070, 0, 0, new byte[0], time);
                        storage.prepareChild(tx, candidate, 0, "user", Fcb.Type.DIRECTORY, 075, 0, 1, new byte[0], time);
                        tx.user(new User(0, 0, rootHome.id(), "root", "root", time), credential);
                        tx.validatePhysical();
                        tx.identities().validateBootstrap(tx.hierarchy());
                        try {
                            tx.commit();
                        } catch (IOException | RuntimeException failure) {
                            // Con la exclusión adquirida, el propietario sigue abierto y sólo un Rollback fallido puede dejarlo FAULTED.
                            try {
                                storage.ready();
                            } catch (IllegalStateException faulted) {
                                failure.addSuppressed(new IndexedStorage.IndeterminateFormat(
                                        "Persisted bootstrap content indeterminate; format status remains INCOMPLETE", faulted));
                            }
                            throw failure;
                        }
                    }
                    storage.completed(IndexedStorage.Step.BOOTSTRAP_PERSISTED);
                    if (storage.formatted()) throw new IllegalStateException("Bootstrap prematurely published");
                    storage.inspect();
                    try (var persisted = storage.begin()) {
                        persisted.identities().validateBootstrap(persisted.hierarchy());
                    }
                    storage.publishFormat();
                }
                return new OperationalFileSystem(storage);
            } catch (IOException | RuntimeException | Error e) {
                closeOnFailure(storage, e);
                throw e;
            }
        }
    }

    /**
     * Monta la imagen y verifica sus estructuras operativas.
     *
     * @param path ruta de la imagen en el host
     * @return File System abierto
     * @throws IOException si falla la operación de entrada o salida
     */
    public static OperationalFileSystem mount(Path path) throws IOException {
        return mount(path, step -> {});
    }

    /**
     * Monta la imagen con la coordinación indicada.
     *
     * @param path ruta de la imagen en el host
     * @param completion observador de los pasos físicos
     * @return File System abierto
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    static OperationalFileSystem mount(Path path, IndexedStorage.Completion completion) throws IOException {
        var storage = IndexedStorage.open(path, Clock.systemUTC(), completion);
        try {
            if (!storage.formatted()) throw new IllegalArgumentException("Incomplete filesystem");
            validateIdentities(storage);
            return new OperationalFileSystem(storage);
        } catch (IOException | RuntimeException | Error e) {
            closeOnFailure(storage, e);
            throw e;
        }
    }

    /**
     * Comprueba el catálogo de identidades frente a la jerarquía.
     *
     * @param storage autoridad exclusiva de almacenamiento
     * @throws IOException si falla la operación de entrada o salida
     */
    private static void validateIdentities(IndexedStorage storage) throws IOException {
        try (var tx = storage.begin()) { tx.identities().validate(tx.hierarchy()); }
    }

    /**
     * Cierra el recurso conservando la excepción principal.
     *
     * @param storage autoridad exclusiva de almacenamiento
     * @param failure fallo que se debe conservar
     */
    private static void closeOnFailure(IndexedStorage storage, Throwable failure) {
        try { storage.close(); } catch (IOException e) { failure.addSuppressed(e); }
    }

    /**
     * Construye el rechazo de autorización.
     *
     * @return excepción de acceso denegado
     */
    private static SecurityException denied() { return new SecurityException("Access denied"); }

    /**
     * Obtiene el Actor vigente para la operación.
     *
     * @param actor identidad autenticada del solicitante
     * @param catalog catálogo de identidades vigente
     * @return registro del usuario
     */
    private User actor(Actor actor, IdentityCatalog catalog) {
        if (actor == null || actor.authority != this || catalog.users[actor.uid] == null) throw denied();
        return catalog.users[actor.uid];
    }

    /**
     * Exige privilegios de root.
     *
     * @param actor identidad autenticada del solicitante
     * @param catalog catálogo de identidades vigente
     */
    private void root(Actor actor, IdentityCatalog catalog) {
        if (actor(actor, catalog).uid() != 0) throw denied();
    }

    private record Snapshot(User user, Credential credential) implements AutoCloseable {
        /** Descarta los datos temporales de autenticación. */
        @Override public void close() { credential.close(); }
    }

    /**
     * Captura las credenciales necesarias para verificar fuera de la sección crítica.
     *
     * @param u identidad que se codifica o consulta
     * @param tx transacción que acumula los cambios
     * @return estado capturado para la operación
     * @throws IOException si falla la operación de entrada o salida
     */
    private Snapshot snapshot(User u, IndexedStorage.Transaction tx) throws IOException {
        // Para nombres desconocidos se verifica con la misma KDF una credencial ficticia de tamaño fijo.
        Credential credential = u == null ? new Credential(new byte[16], new byte[32]) : tx.credential(u.uid());
        return new Snapshot(u, credential);
    }

    /**
     * Comprueba la vigencia de la identidad capturada.
     *
     * @param snapshot copia del estado observado
     * @param ids catálogo de usuarios y grupos
     * @param tx transacción que acumula los cambios
     * @return true si la identidad y las credenciales siguen vigentes
     * @throws IOException si falla la operación de entrada o salida
     */
    private boolean current(Snapshot snapshot, IdentityCatalog ids, IndexedStorage.Transaction tx) throws IOException {
        User u = snapshot.user();
        if (u == null || !u.equals(ids.users[u.uid()])) return false;
        try (Credential now = tx.credential(u.uid())) { return now.same(snapshot.credential()); }
    }

    /**
     * Autentica al usuario con la credencial vigente y devuelve su Actor.
     *
     * @param username nombre de cuenta
     * @param password contraseña recibida
     * @return identidad autenticada
     * @throws IOException si falla la operación de entrada o salida
     */
    public Actor authenticate(String username, char[] password) throws IOException {
        return authenticate(username, password, null, (actor, home) -> actor);
    }

    @FunctionalInterface
    interface Publication<T> {
        /**
         * Publica la identidad tras confirmar que sigue vigente.
         *
         * @param actor identidad autenticada del solicitante
         * @param home directorio HOME asociado
         * @return resultado producido por la operación
         * @throws IOException si falla la operación de entrada o salida
         */
        T publish(Actor actor, int home) throws IOException; }

    /**
     * Obtiene la identidad del propietario del volumen.
     *
     * @return identidad del propietario del volumen
     * @throws IOException si falla la operación de entrada o salida
     */
    public VirtualDisk.Owner owner() throws IOException {
        synchronized (storage) { storage.ready(); return storage.owner(); }
    }

    /**
     * Consulta el estado FAULTED de la autoridad.
     *
     * @return true si el almacenamiento se encuentra FAULTED
     */
    public boolean faulted() { return storage.faulted(); }

    /**
     * Autentica al usuario y obtiene el Actor correspondiente.
     *
     * @param <T> tipo del resultado de la operación
     * @param username nombre de cuenta
     * @param password contraseña recibida
     * @param coordination lock de coordinación con el Runtime
     * @param publication acción que publica la autenticación validada
     * @return resultado producido por la operación
     * @throws IOException si falla la operación de entrada o salida
     */
    <T> T authenticate(String username, char[] password, Lock coordination, Publication<T> publication)
            throws IOException {
        Snapshot captured;
        if (coordination != null) coordination.lock();
        try {
            synchronized (storage) {
                try (var tx = storage.begin()) { captured = snapshot(tx.identities().user(username), tx); }
            }
        } finally { if (coordination != null) coordination.unlock(); }
        try (captured) {
            storage.completed(IndexedStorage.Step.CREDENTIAL_SNAPSHOT);
            boolean verified = Passwords.verify(captured.credential(), password);
            if (coordination != null) coordination.lock();
            try {
                synchronized (storage) {
                    try (var tx = storage.begin()) {
                        if (!verified || !current(captured, tx.identities(), tx)) throw denied();
                        return publication.publish(new Actor(this, captured.user().uid()), captured.user().home());
                    }
                }
            } finally { if (coordination != null) coordination.unlock(); }
        }
    }

    /**
     * Crea un grupo tras comprobar privilegios y capacidad.
     *
     * @param actor identidad autenticada del solicitante
     * @param name nombre exacto que se procesa
     * @return registro del grupo
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public Group createGroup(Actor actor, String name) throws IOException {
        synchronized (storage) {
            try (var tx = storage.begin()) {
                var ids = tx.identities();
                root(actor, ids);
                Identity.name(name);
                if (ids.group(name) != null) throw new IllegalArgumentException("Duplicate group name");
                var group = new Group(IdentityCatalog.firstFree(ids.groups, 2), name, storage.now());
                tx.group(group);
                tx.commit();
                return group;
            }
        }
    }

    /**
     * Crea el usuario y su HOME de forma atómica.
     *
     * @param actor identidad autenticada del solicitante
     * @param username nombre de cuenta
     * @param fullName nombre completo del usuario
     * @param primaryGroup grupo primario solicitado
     * @param password contraseña recibida
     * @param confirmation confirmación de la nueva contraseña
     * @return registro del usuario
     * @throws IOException si falla la operación de entrada o salida
     */
    public User createUser(Actor actor, String username, String fullName, String primaryGroup,
                           char[] password, char[] confirmation) throws IOException {
        return createUser(actor, username, fullName, primaryGroup, password, confirmation, null);
    }

    /**
     * Coordina la preparación de credenciales y la publicación del usuario. El lock opcional sólo
     * protege las fases de almacenamiento y se libera durante la KDF.
     *
     * @param actor identidad autenticada del solicitante
     * @param username nombre de cuenta
     * @param fullName nombre completo del usuario
     * @param primaryGroup grupo primario solicitado
     * @param password contraseña recibida
     * @param confirmation confirmación de la nueva contraseña
     * @param coordination lock de coordinación con el Runtime
     * @return registro del usuario
     * @throws IOException si falla la operación de entrada o salida
     */
    User createUser(Actor actor, String username, String fullName, String primaryGroup,
                    char[] password, char[] confirmation, Lock coordination) throws IOException {
        lock(coordination);
        try {
            synchronized (storage) {
                try (var tx = storage.begin()) {
                    var ids = tx.identities();
                    root(actor, ids);
                    Identity.name(username);
                    Identity.fullName(fullName);
                    checkNewAccount(ids, tx.hierarchy(), username, primaryGroup);
                }
            }
        } finally {
            unlock(coordination);
        }
        storage.completed(IndexedStorage.Step.CREDENTIAL_SNAPSHOT);
        try (Credential credential = Passwords.establish(password, confirmation)) {
            lock(coordination);
            try {
                synchronized (storage) {
                    try (var tx = storage.begin()) {
                        tx.retainCredentials(1);
                        var ids = tx.identities();
                        root(actor, ids);
                        var tree = tx.hierarchy();
                        Group group = checkNewAccount(ids, tree, username, primaryGroup);
                        int uid = IdentityCatalog.firstFree(ids.users, 1);
                        long time = storage.now();
                        Fcb home = storage.prepareChild(tx, tree, 2, username, Fcb.Type.DIRECTORY,
                                070, uid, group.gid(), new byte[0], time);
                        var user = new User(uid, group.gid(), home.id(), username, fullName, time);
                        tx.user(user, credential);
                        tx.identities().validate(tree);
                        tx.commit();
                        return user;
                    }
                }
            } finally {
                unlock(coordination);
            }
        }
    }

    /**
     * Adquiere la exclusión de la operación.
     *
     * @param coordination lock de coordinación con el Runtime
     */
    private static void lock(Lock coordination) {
        if (coordination != null) coordination.lock();
    }

    /**
     * Libera la exclusión de la operación.
     *
     * @param coordination lock de coordinación con el Runtime
     */
    private static void unlock(Lock coordination) {
        if (coordination != null) coordination.unlock();
    }

    /**
     * Comprueba nombre, grupo y capacidad antes de crear la cuenta.
     *
     * @param ids catálogo de usuarios y grupos
     * @param tree vista de la jerarquía de directorios
     * @param username nombre de cuenta
     * @param primaryGroup grupo primario solicitado
     * @return registro del grupo
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     * @throws CapacityExceeded si la capacidad disponible resulta insuficiente
     */
    private static Group checkNewAccount(IdentityCatalog ids, DirectoryHierarchy tree, String username, String primaryGroup) {
        Group group = ids.group(primaryGroup == null ? "users" : primaryGroup);
        if (group == null || group.gid() == 0 || ids.user(username) != null)
            throw new IllegalArgumentException("Invalid primary group or duplicate user");
        if (tree.entries(2).stream().anyMatch(entry -> entry.name().equals(username)))
            throw new IllegalArgumentException("HOME name already in use");
        IdentityCatalog.firstFree(ids.users, 1);
        for (int slot = 1; slot < tree.records.length; slot++)
            if (tree.records[slot] == null) return group;
        throw new CapacityExceeded("FCB table full");
    }

    /**
     * Actualiza las credenciales aplicando las reglas de cambio propio o administrativo.
     *
     * @param actor identidad autenticada del solicitante
     * @param username nombre de cuenta
     * @param oldPassword contraseña actual
     * @param password contraseña recibida
     * @param confirmation confirmación de la nueva contraseña
     * @throws IOException si falla la operación de entrada o salida
     */
    public void changePassword(Actor actor, String username, char[] oldPassword,
                               char[] password, char[] confirmation) throws IOException {
        changePassword(actor, username, oldPassword, password, confirmation, null);
    }

    /**
     * Coordina la derivación y revalidación antes de actualizar la contraseña. El lock opcional sólo
     * protege las fases de almacenamiento y se libera durante la KDF.
     *
     * @param actor identidad autenticada del solicitante
     * @param username nombre de cuenta
     * @param oldPassword contraseña actual
     * @param password contraseña recibida
     * @param confirmation confirmación de la nueva contraseña
     * @param coordination lock de coordinación con el Runtime
     * @throws IOException si falla la operación de entrada o salida
     */
    void changePassword(Actor actor, String username, char[] oldPassword,
                        char[] password, char[] confirmation, Lock coordination) throws IOException {
        Snapshot target;
        boolean own;
        lock(coordination);
        try {
            synchronized (storage) {
                try (var tx = storage.begin()) {
                    var ids = tx.identities();
                    User acting = actor(actor, ids);
                    own = acting.name().equals(username);
                    if (!own && acting.uid() != 0) throw denied();
                    User destination = ids.user(username);
                    if (destination == null) throw denied();
                    target = snapshot(destination, tx);
                }
            }
        } finally {
            unlock(coordination);
        }
        try (target) {
            storage.completed(IndexedStorage.Step.CREDENTIAL_SNAPSHOT);
            if (own && !Passwords.verify(target.credential(), oldPassword)) throw denied();
            try (Credential fresh = Passwords.establish(password, confirmation)) {
                lock(coordination);
                try {
                    synchronized (storage) {
                        try (var tx = storage.begin()) {
                            tx.retainCredentials(2);
                            var ids = tx.identities();
                            User acting = actor(actor, ids);
                            boolean allowed = acting.uid() == 0 || acting.uid() == target.user().uid();
                            if (!allowed || !current(target, ids, tx)) throw denied();
                            tx.user(target.user(), fresh);
                            tx.commit();
                        }
                    }
                } finally {
                    unlock(coordination);
                }
            }
        }
    }

    /** Perfil público del Actor autenticado y de su directorio actual. */
    public record Profile(String username, String fullName, int uid, String group,
                          String volume, String cwdPath) {}

    /**
     * Obtiene los datos de perfil permitidos.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @return perfil del usuario y su contexto
     * @throws IOException si falla la operación de entrada o salida
     */
    public Profile profile(Actor actor, int cwd) throws IOException {
        synchronized (storage) {
            User user;
            Group group;
            try (var tx = storage.begin()) {
                var ids = tx.identities();
                user = actor(actor, ids);
                group = ids.groups[user.gid()];
            }
            String cwdPath = storage.absolutePath(cwd);
            String volume = storage.volume();
            return new Profile(user.name(), user.fullName(), user.uid(), group.name(), volume, cwdPath);
        }
    }

    /**
     * Valida la pertenencia y vigencia del Actor.
     *
     * @param actor identidad autenticada del solicitante
     * @return registro del usuario
     * @throws IOException si falla la operación de entrada o salida
     */
    private User activeActor(Actor actor) throws IOException {
        try (var tx = storage.begin()) { return actor(actor, tx.identities()); }
    }

    /**
     * Lista las entradas accesibles del directorio.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param path ruta virtual del recurso
     * @return entradas del directorio
     * @throws IOException si falla la operación de entrada o salida
     */
    public List<DirectoryEntry> list(Actor actor, int cwd, String path) throws IOException {
        synchronized (storage) {
            User u = activeActor(actor);
            var tree = storage.hierarchy();
            Fcb dir = tree.resolveAuthorized(cwd, path, FOLLOW_FINAL_LINK, u).resource();
            u.require(dir, 5);
            return List.copyOf(tree.entries(dir.id()));
        }
    }

    /**
     * Resuelve un directorio accesible.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param path ruta virtual del recurso
     * @return identificador del directorio autorizado
     * @throws IOException si falla la operación de entrada o salida
     */
    public int directory(Actor actor, int cwd, String path) throws IOException {
        synchronized (storage) {
            User user = activeActor(actor);
            Fcb target = storage.hierarchy().resolveAuthorized(cwd, path, FOLLOW_FINAL_LINK, user).resource();
            // Un archivo o link a archivo tiene tipo incompatible independientemente de sus permisos.
            if (target.type() != Fcb.Type.DIRECTORY) throw new DirectoryHierarchy.InvalidType();
            user.require(target, 1);
            return target.id();
        }
    }

    /**
     * Exige que el destino sea un archivo regular.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param path ruta virtual del recurso
     * @param write indica si se requiere escritura
     * @return identificador del archivo regular autorizado
     * @throws IOException si falla la operación de entrada o salida
     */
    public int regularFile(Actor actor, int cwd, String path, boolean write) throws IOException {
        // El editor también lee el contenido inicial. Su WRITE handle requiere r+w.
        synchronized (storage) { return file(actor, cwd, path, write ? 6 : 4).id(); }
    }

    /**
     * Resuelve el recurso aplicando los permisos solicitados.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param path ruta virtual del recurso
     * @param mask bits de permiso exigidos
     * @return FCB del recurso
     * @throws IOException si falla la operación de entrada o salida
     */
    private Fcb file(Actor actor, int cwd, String path, int mask) throws IOException {
        User u = activeActor(actor);
        Fcb fcb = storage.hierarchy().resolveAuthorized(cwd, path, FOLLOW_FINAL_LINK, u).resource();
        // El tipo DIRECTORY es incompatible independientemente de sus permisos.
        if (fcb.type() != Fcb.Type.FILE) throw new DirectoryHierarchy.InvalidType();
        u.require(fcb, mask);
        return fcb;
    }

    /**
     * Lee contenido tras verificar acceso.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param path ruta virtual del recurso
     * @param offset desplazamiento inicial en bytes
     * @param length longitud solicitada
     * @return bytes del tramo solicitado
     * @throws IOException si falla la operación de entrada o salida
     */
    public byte[] read(Actor actor, int cwd, String path, long offset, int length) throws IOException {
        synchronized (storage) { return storage.read(file(actor, cwd, path, 4).id(), offset, length); }
    }

    /**
     * Lee el rango del archivo asociado al handle con los permisos actuales. El handle se vincula al
     * FCB. Cada lectura reconstruye y autoriza su ruta vigente antes de entregar más bytes.
     *
     * @param actor identidad autenticada del solicitante
     * @param fcbId identificador del FCB
     * @param offset desplazamiento inicial en bytes
     * @param maximum cantidad máxima de bytes
     * @return bytes del rango del archivo asociado al handle con los permisos actuales
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public byte[] readOpened(Actor actor, int fcbId, long offset, int maximum) throws IOException {
        synchronized (storage) {
            Fcb fcb = openedFile(actor, fcbId, 4);
            if (offset < 0 || offset > fcb.size()) throw new IllegalArgumentException("Offset outside the file");
            int length = (int) Math.min(maximum, fcb.size() - offset);
            return storage.read(fcbId, offset, length);
        }
    }

    /**
     * Guarda el contenido del archivo abierto tras revalidar permisos. Guarda en el FCB vinculado
     * aunque cambie la ruta original. Revalida Write y reemplaza el contenido en una transacción con
     * Rollback.
     *
     * @param actor identidad autenticada del solicitante
     * @param fcbId identificador del FCB
     * @param content contenido del recurso en bytes
     * @throws IOException si falla la operación de entrada o salida
     */
    public void writeOpened(Actor actor, int fcbId, byte[] content) throws IOException {
        synchronized (storage) {
            openedFile(actor, fcbId, 2);
            storage.replace(fcbId, content);
        }
    }

    /**
     * Valida el archivo asociado al handle y su modo de acceso. Resuelve desde root la ruta vigente
     * del FCB abierto y comprueba la máscara solicitada.
     *
     * @param actor identidad autenticada del solicitante
     * @param fcbId identificador del FCB
     * @param mask bits de permiso exigidos
     * @return FCB del recurso
     * @throws IOException si falla la operación de entrada o salida
     */
    private Fcb openedFile(Actor actor, int fcbId, int mask) throws IOException {
        User user = activeActor(actor);
        var tree = storage.hierarchy();
        Fcb fcb = tree.resolveAuthorized(0, tree.path(fcbId), NO_FOLLOW_FINAL_LINK, user).resource();
        if (fcb.id() != fcbId || fcb.type() != Fcb.Type.FILE) throw denied();
        user.require(fcb, mask);
        return fcb;
    }

    // FS-F12 — Consultas de sólo lectura.

    /**
     * Construye el informe global del File System. Cualquier Actor autenticado puede consultar
     * nombre, capacidad, espacio usado y disponible.
     *
     * @param actor identidad autenticada del solicitante
     * @return informe con sus campos ordenados
     * @throws IOException si falla la operación de entrada o salida
     */
    Report info(Actor actor) throws IOException {
        synchronized (storage) {
            Caller caller = caller(actor);
            var views = new FileSystemViews(storage, storage.hierarchy(), caller.identities(), List.of());
            return views.info();
        }
    }

    /**
     * Exige root y obtiene la página de inspección. Expone el FCB de un recurso que el Actor puede
     * consultar.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param args argumentos de la llamada
     * @param page página solicitada
     * @param handles handles visibles en la Open File Table
     * @return informe con sus campos ordenados
     * @throws IOException si falla la operación de entrada o salida
     */
    Report inspect(Actor actor,int cwd,List<String> args,int page,List<FileSystemViews.OpenHandle> handles) throws IOException {
        synchronized(storage) {
            Caller caller=caller(actor);
            if(caller.user().uid()!=0) throw denied();
            return new FileSystemViews(storage,storage.hierarchy(),caller.identities(),handles)
                    .inspection(caller.user(),cwd,args,page);
        }
    }

    /**
     * Obtiene los metadatos del recurso autorizado.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param path ruta virtual del recurso
     * @param handles handles visibles en la Open File Table
     * @param page página solicitada
     * @return informe con sus campos ordenados
     * @throws IOException si falla la operación de entrada o salida
     */
    Report viewFcb(Actor actor, int cwd, String path, List<FileSystemViews.OpenHandle> handles,int page) throws IOException {
        synchronized (storage) {
            Caller caller = caller(actor);
            var views = new FileSystemViews(storage, storage.hierarchy(), caller.identities(), handles);
            return views.viewFcb(caller.user(), cwd, path,page);
        }
    }

    /**
     * Reemplaza el contenido del destino autorizado.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param path ruta virtual del recurso
     * @param content contenido del recurso en bytes
     * @throws IOException si falla la operación de entrada o salida
     */
    public void write(Actor actor, int cwd, String path, byte[] content) throws IOException {
        synchronized (storage) { storage.replace(file(actor, cwd, path, 2).id(), content); }
    }

    /**
     * Crea el recurso bajo el directorio autorizado. Primitiva de creación de un hijo vacío para
     * clientes autorizados.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param path ruta virtual del recurso
     * @param type tipo que selecciona la operación
     * @return FCB del recurso
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public Fcb create(Actor actor, int cwd, String path, Fcb.Type type) throws IOException {
        synchronized (storage) {
            User u = activeActor(actor);
            if (type != Fcb.Type.FILE && type != Fcb.Type.DIRECTORY) throw new IllegalArgumentException("Invalid child type");
            var tree = storage.hierarchy();
            var parent = tree.resolveAuthorized(cwd, path, RESOLVE_PARENT, u);
            u.require(parent.resource(), 3);
            try (var tx = storage.begin()) {
                Fcb child = storage.prepareChild(tx, tree, parent.resource().id(), parent.finalName(), type,
                        type == Fcb.Type.FILE ? 060 : 070, u.uid(), u.gid(), new byte[0], storage.now());
                tx.commit();
                return child;
            }
        }
    }

    // FS-F08 — Operaciones sobre recursos.

    /** El recurso es un directorio de sistema permanente o un HOME registrado. */
    public static final class ProtectedResource extends IllegalArgumentException {
        /** Indica que la operación afectaría un recurso protegido. */
        ProtectedResource() { super("Protected resource"); }
    }

    /** Una Session mantiene un handle abierto sobre el recurso. */
    public static final class ResourceOpen extends IllegalArgumentException {
        /** Indica que un handle abierto impide la operación. */
        ResourceOpen() { super("Resource is open"); }
    }

    /** Una Session utiliza el directorio como CWD. */
    public static final class DirectoryInUse extends IllegalArgumentException {
        /** Indica que una Session utiliza el directorio como CWD. */
        DirectoryInUse() { super("Directory is a current working directory"); }
    }

    /** Estado volátil que protege los FCB abiertos y los CWD durante la eliminación. */
    public record InUse(Set<Integer> openFiles, Set<Integer> workingDirectories) {
        public static final InUse NONE = new InUse(Set.of(), Set.of());
    }

    /**
     * Una fila identifica un recurso. La profundidad cero corresponde al hijo directo y sólo los
     * links tienen destino.
     */
    public record Listed(int depth, String name, Fcb fcb, String owner, String group, boolean denied, String target) {}

    /** Rutas absolutas con coincidencia exacta y número de subárboles omitidos por permisos. */
    public record Search(List<String> paths, int skipped) {}

    private record Caller(User user, IdentityCatalog identities) {}

    /**
     * Valida al Actor de la llamada.
     *
     * @param actor identidad autenticada del solicitante
     * @return contexto del Actor
     * @throws IOException si falla la operación de entrada o salida
     */
    private Caller caller(Actor actor) throws IOException {
        try (var tx = storage.begin()) {
            var ids = tx.identities();
            return new Caller(actor(actor, ids), ids);
        }
    }

    /**
     * Evalúa los permisos del Actor sobre el FCB.
     *
     * @param user usuario cuyos permisos se evalúan
     * @param resource recurso sujeto a comprobación
     * @param mask bits de permiso exigidos
     * @return true si el Actor dispone de los permisos solicitados
     */
    private static boolean permits(User user, Fcb resource, int mask) {
        try {
            user.require(resource, mask);
            return true;
        } catch (SecurityException denied) {
            return false;
        }
    }

    /**
     * Crea los directorios solicitados dentro de una transacción. La creación es atómica. Una ruta
     * posterior puede usar un directorio creado en la misma llamada.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param paths rutas de la solicitud
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public void makeDirectories(Actor actor, int cwd, List<String> paths) throws IOException {
        if (paths.isEmpty()) throw new IllegalArgumentException("No paths");
        synchronized (storage) {
            User user = activeActor(actor);
            var tree = storage.hierarchy();
            try (var tx = storage.begin()) {
                long time = storage.now();
                for (String path : paths) {
                    var parent = tree.resolveAuthorized(cwd, path, RESOLVE_PARENT, user);
                    user.require(parent.resource(), 3);
                    storage.prepareChild(tx, tree, parent.resource().id(), parent.finalName(), Fcb.Type.DIRECTORY,
                            070, user.uid(), user.gid(), new byte[0], time);
                }
                tx.commit();
            }
        }
    }

    /**
     * Recoge las filas del listado autorizado. Ordena por directorios, archivos, links y nombre. En
     * modo recursivo usa preorden y marca los subárboles sin r+x. Un archivo o link final se lista
     * por su nombre sin seguirlo.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param path ruta virtual del recurso
     * @param recursive indica si se incluyen descendientes
     * @return filas visibles del listado
     * @throws IOException si falla la operación de entrada o salida
     */
    public List<Listed> listing(Actor actor, int cwd, String path, boolean recursive) throws IOException {
        var result = new ArrayList<Listed>();
        visitListing(actor, cwd, path, recursive, result::add);
        return result;
    }

    /**
     * Obtiene la revisión de almacenamiento usada para validar el cursor.
     *
     * @return la revisión usada para validar el cursor
     */
    long revision() { return storage.revision(); }

    /**
     * Visita las filas en orden y omite subárboles inaccesibles.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param path ruta virtual del recurso
     * @param recursive indica si se incluyen descendientes
     * @param visit consumidor de las filas visitadas
     * @throws IOException si falla la operación de entrada o salida
     */
    void visitListing(Actor actor, int cwd, String path, boolean recursive,
                      java.util.function.Predicate<Listed> visit) throws IOException {
        synchronized (storage) {
            Caller caller = caller(actor);
            User user = caller.user();
            var tree = storage.hierarchy();
            Fcb target = tree.resolveAuthorized(cwd, path, NO_FOLLOW_FINAL_LINK, user).resource();
            if (target.type() != Fcb.Type.DIRECTORY) {
                visit.test(listed(caller, tree, 0, path, target, false));
                return;
            }
            user.require(target, 5);
            var pending = new ArrayDeque<Listed>();
            pushChildren(pending, caller, tree, target.id(), 0);
            while (!pending.isEmpty()) {
                Listed item = pending.pop();
                boolean directory = item.fcb().type() == Fcb.Type.DIRECTORY;
                boolean descend = recursive && directory && permits(user, item.fcb(), 5);
                boolean denied = recursive && directory && !descend;
                if (!visit.test(denied ? listed(caller, tree, item.depth(), item.name(), item.fcb(), true) : item)) break;
                if (descend) pushChildren(pending, caller, tree, item.fcb().id(), item.depth() + 1);
            }
        }
    }

    /**
     * Construye la fila visible del recurso.
     *
     * @param caller contexto de identidad del solicitante
     * @param tree vista de la jerarquía de directorios
     * @param depth profundidad relativa del recorrido
     * @param name nombre exacto que se procesa
     * @param fcb registro del recurso
     * @param denied indica si se denegó el acceso al subárbol
     * @return fila del listado
     */
    private static Listed listed(Caller caller, DirectoryHierarchy tree, int depth, String name, Fcb fcb,
                                 boolean denied) {
        String owner = caller.identities().users[fcb.owner()].name();
        String group = caller.identities().groups[fcb.group()].name();
        String target = fcb.type() == Fcb.Type.SYMBOLIC_LINK ? tree.linkTarget(fcb.id()) : "";
        return new Listed(depth, name, fcb, owner, group, denied, target);
    }

    /**
     * Asigna el orden de presentación al tipo.
     *
     * @param fcb registro del recurso
     * @return posición del tipo en el orden de presentación
     */
    private static int typeOrder(Fcb fcb) {
        return switch (fcb.type()) {
            case DIRECTORY -> 0;
            case FILE -> 1;
            case SYMBOLIC_LINK -> 2;
        };
    }

    /**
     * Apila los hijos para recorrerlos en el orden del listado.
     *
     * @param pending elementos pendientes del recorrido
     * @param caller contexto de identidad del solicitante
     * @param tree vista de la jerarquía de directorios
     * @param directory directorio del recorrido
     * @param depth profundidad relativa del recorrido
     */
    private static void pushChildren(ArrayDeque<Listed> pending, Caller caller, DirectoryHierarchy tree,
                                     int directory, int depth) {
        var children = new ArrayList<Listed>();
        for (DirectoryEntry entry : tree.entries(directory)) {
            children.add(listed(caller, tree, depth, entry.name(), tree.active(entry.child()), false));
        }
        children.sort(Comparator.comparingInt((Listed item) -> typeOrder(item.fcb())).thenComparing(Listed::name));
        // La pila extrae primero el primer hijo ordenado.
        for (Listed child : children.reversed()) pending.push(child);
    }

    /**
     * Prevalida los destinos y confirma su eliminación conjunta. Expande el glob final distinguiendo
     * mayúsculas y exige r+x en el padre. Comprueba todos los destinos antes del único Commit. Los
     * directorios no vacíos requieren recursión.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param pathOrPattern ruta con posible glob en su último componente
     * @param recursive indica si se incluyen descendientes
     * @param inUse handles y CWD que protegen recursos en uso
     * @throws IOException si falla la operación de entrada o salida
     */
    public void remove(Actor actor, int cwd, String pathOrPattern, boolean recursive, InUse inUse)
            throws IOException {
        Objects.requireNonNull(inUse);
        synchronized (storage) {
            Caller caller = caller(actor);
            User user = caller.user();
            var tree = storage.hierarchy();
            var protectedIds = protectedIds(caller.identities());
            var removals = new ArrayList<Removal>();
            for (Removal target : targets(tree, user, cwd, pathOrPattern)) {
                user.require(tree.active(target.parent()), 3);
                collectPostorder(tree, user, target, recursive, protectedIds, inUse, removals);
            }
            try (var tx = storage.begin()) {
                long time = storage.now();
                for (Removal removal : removals)
                    storage.prepareRemove(tx, tree, removal.parent(), removal.entry(), time);
                tree.validateCandidate();
                tx.commit();
            }
        }
    }

    private record Removal(int parent, DirectoryEntry entry) {}

    /**
     * Reúne los identificadores protegidos contra movimiento y eliminación.
     *
     * @param ids catálogo de usuarios y grupos
     * @return identificadores protegidos
     */
    private static Set<Integer> protectedIds(IdentityCatalog ids) {
        var result = new HashSet<>(Set.of(0, 1, 2));
        for (User u : ids.users) if (u != null) result.add(u.home());
        return result;
    }

    /**
     * Comprueba si el nombre contiene comodines.
     *
     * @param name nombre exacto que se procesa
     * @return true si aparecen comodines en el nombre
     */
    private static boolean isGlob(String name) {
        return name.indexOf('*') >= 0 || name.indexOf('?') >= 0;
    }

    /**
     * Expande el segmento final tras autorizar el acceso al padre.
     *
     * @param tree vista de la jerarquía de directorios
     * @param user usuario cuyos permisos se evalúan
     * @param cwd identificador del directorio de trabajo
     * @param pathOrPattern ruta con posible glob en su último componente
     * @return destinos de eliminación
     */
    private static List<Removal> targets(DirectoryHierarchy tree, User user, int cwd, String pathOrPattern) {
        int slash = pathOrPattern.lastIndexOf('/');
        String last = pathOrPattern.substring(slash + 1);
        if (!isGlob(last)) {
            var parent = tree.resolveAuthorized(cwd, pathOrPattern, RESOLVE_PARENT, user);
            int parentId = parent.resource().id();
            return List.of(new Removal(parentId, tree.lookup(parentId, parent.finalName())));
        }
        String directoryPath = slash < 0 ? "." : slash == 0 ? "/" : pathOrPattern.substring(0, slash);
        Fcb directory = tree.resolveAuthorized(cwd, directoryPath, FOLLOW_FINAL_LINK, user).resource();
        user.require(directory, 5);
        Pattern glob = globPattern(last);
        var matches = new ArrayList<Removal>();
        for (DirectoryEntry entry : tree.entries(directory.id()))
            if (glob.matcher(entry.name()).matches()) matches.add(new Removal(directory.id(), entry));
        if (matches.isEmpty()) throw new DirectoryHierarchy.MissingEntry();
        matches.sort(Comparator.comparing(removal -> removal.entry().name()));
        return matches;
    }

    /**
     * Compila los comodines de nombres respetando mayúsculas. El asterisco representa cero o más
     * caracteres y el signo de interrogación uno. Los demás son literales.
     *
     * @param glob patrón del nombre final
     * @return patrón compilado para el nombre
     */
    static Pattern globPattern(String glob) {
        var regex = new StringBuilder();
        glob.codePoints().forEach(c -> {
            if (c == '*') regex.append(".*");
            else if (c == '?') regex.append('.');
            else regex.append(Pattern.quote(Character.toString(c)));
        });
        return Pattern.compile(regex.toString(), Pattern.DOTALL);
    }

    /**
     * Recoge el subárbol en postorden para su eliminación.
     *
     * @param tree vista de la jerarquía de directorios
     * @param user usuario cuyos permisos se evalúan
     * @param root raíz del recorrido
     * @param recursive indica si se incluyen descendientes
     * @param protectedIds identificadores protegidos
     * @param inUse handles y CWD que protegen recursos en uso
     * @param removals recursos preparados para eliminación
     */
    private static void collectPostorder(DirectoryHierarchy tree, User user, Removal root, boolean recursive,
                                         Set<Integer> protectedIds, InUse inUse, List<Removal> removals) {
        // La primera visita apila hijos y la segunda emite el padre después de ellos.
        record Frame(Removal removal, boolean expanded) {}
        var pending = new ArrayDeque<Frame>();
        pending.push(new Frame(root, false));
        while (!pending.isEmpty()) {
            Frame frame = pending.pop();
            Fcb resource = tree.active(frame.removal().entry().child());
            if (frame.expanded()) {
                removals.add(frame.removal());
                continue;
            }
            if (protectedIds.contains(resource.id())) throw new ProtectedResource();
            if (inUse.openFiles().contains(resource.id())) throw new ResourceOpen();
            if (inUse.workingDirectories().contains(resource.id())) throw new DirectoryInUse();
            pending.push(new Frame(frame.removal(), true));
            if (resource.type() != Fcb.Type.DIRECTORY) continue;
            List<DirectoryEntry> children = tree.entries(resource.id());
            if (children.isEmpty()) continue;
            if (!recursive) throw new DirectoryHierarchy.NotEmpty();
            // Eliminar el contenido exige r+x para enumerarlo y w+x para modificar las entradas.
            user.require(resource, 7);
            for (DirectoryEntry child : children) pending.push(new Frame(new Removal(resource.id(), child), false));
        }
    }

    /**
     * Mueve o renombra el recurso conservando su FCB. Un directorio de destino existente recibe el
     * nombre de origen. Conserva FCB, contenido, handles y CWD y rechaza sobrescrituras.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param source origen de la operación
     * @param destination destino de la operación
     * @throws IOException si falla la operación de entrada o salida
     */
    public void move(Actor actor, int cwd, String source, String destination) throws IOException {
        synchronized (storage) {
            Caller caller = caller(actor);
            User user = caller.user();
            var tree = storage.hierarchy();
            var from = tree.resolveAuthorized(cwd, source, RESOLVE_PARENT, user);
            int oldParent = from.resource().id();
            DirectoryEntry entry = tree.lookup(oldParent, from.finalName());
            if (protectedIds(caller.identities()).contains(entry.child())) throw new ProtectedResource();
            int newParent;
            String name;
            Fcb existing = existingDestination(tree, user, cwd, destination);
            if (existing == null) {
                var to = tree.resolveAuthorized(cwd, destination, RESOLVE_PARENT, user);
                newParent = to.resource().id();
                name = to.finalName();
            } else if (existing.type() == Fcb.Type.DIRECTORY) {
                newParent = existing.id();
                name = from.finalName();
            } else {
                throw new DirectoryHierarchy.AlreadyExists();
            }
            user.require(tree.active(oldParent), 3);
            user.require(tree.active(newParent), 3);
            try (var tx = storage.begin()) {
                storage.prepareMove(tx, tree, oldParent, entry, newParent, name, storage.now());
                tree.validateCandidate();
                tx.commit();
            }
        }
    }

    /**
     * Resuelve el destino existente del movimiento. Devuelve null sólo si falta el componente final.
     * Un link de destino existente cuenta como recurso incluso si está roto.
     *
     * @param tree vista de la jerarquía de directorios
     * @param user usuario cuyos permisos se evalúan
     * @param cwd identificador del directorio de trabajo
     * @param destination destino de la operación
     * @return FCB del recurso
     */
    private static Fcb existingDestination(DirectoryHierarchy tree, User user, int cwd, String destination) {
        try {
            return tree.resolveAuthorized(cwd, destination, NO_FOLLOW_FINAL_LINK, user).resource();
        } catch (DirectoryHierarchy.MissingEntry missing) {
            // Propaga el fallo si falta un componente intermedio.
            tree.resolveAuthorized(cwd, destination, RESOLVE_PARENT, user);
            return null;
        }
    }

    /**
     * Busca coincidencias exactas en los subárboles accesibles. Busca el nombre exacto sin leer
     * contenido ni seguir links.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param name nombre exacto que se procesa
     * @param path ruta virtual del recurso
     * @return coincidencias y subárboles omitidos
     * @throws IOException si falla la operación de entrada o salida
     */
    public Search whereis(Actor actor, int cwd, String name, String path) throws IOException {
        DirectoryEntry.validateName(name);
        synchronized (storage) {
            User user = activeActor(actor);
            var tree = storage.hierarchy();
            Fcb start = tree.resolveAuthorized(cwd, path, FOLLOW_FINAL_LINK, user).resource();
            if (start.type() != Fcb.Type.DIRECTORY) throw new DirectoryHierarchy.InvalidType();
            user.require(start, 5);
            var matches = new ArrayList<String>();
            int skipped = 0;
            var pending = new ArrayDeque<Integer>();
            pending.push(start.id());
            while (!pending.isEmpty()) {
                int directory = pending.pop();
                for (DirectoryEntry entry : tree.entries(directory)) {
                    Fcb child = tree.active(entry.child());
                    if (entry.name().equals(name)) matches.add(tree.path(child.id()));
                    if (child.type() != Fcb.Type.DIRECTORY) continue;
                    if (permits(user, child, 5)) pending.push(child.id());
                    else skipped++;
                }
            }
            Collections.sort(matches);
            return new Search(matches, skipped);
        }
    }

    // FS-F09 — Links y permisos.

    /**
     * Crea un symbolic link con destino de archivo autorizado. Almacena literalmente el destino. Si
     * es relativo se resuelve desde el padre del link y al crearlo debe designar un archivo regular
     * legible.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param target destino solicitado
     * @param linkPath ruta del nuevo symbolic link
     * @throws IOException si falla la operación de entrada o salida
     */
    public void link(Actor actor, int cwd, String target, String linkPath) throws IOException {
        if (target.endsWith("/")) throw new DirectoryHierarchy.InvalidType();
        synchronized (storage) {
            User user = activeActor(actor);
            var tree = storage.hierarchy();
            var parent = tree.resolveAuthorized(cwd, linkPath, RESOLVE_PARENT, user);
            int parentId = parent.resource().id();
            user.require(parent.resource(), 3);
            Fcb destination = tree.resolveAuthorized(parentId, target, FOLLOW_FINAL_LINK, user).resource();
            if (destination.type() != Fcb.Type.FILE) throw new DirectoryHierarchy.InvalidType();
            user.require(destination, 4);
            byte[] content = target.getBytes(StandardCharsets.UTF_8);
            try (var tx = storage.begin()) {
                storage.prepareChild(tx, tree, parentId, parent.finalName(), Fcb.Type.SYMBOLIC_LINK, 077,
                        user.uid(), user.gid(), content, storage.now());
                tx.commit();
            }
        }
    }

    /**
     * Modifica los bits de permiso tras comprobar la autorización. Sólo el propietario o root puede
     * cambiar el modo. Se sigue el link final.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param mode máscara de permisos de propietario y grupo
     * @param path ruta virtual del recurso
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public void changeMode(Actor actor, int cwd, int mode, String path) throws IOException {
        if (mode < 0 || mode > 077) throw new IllegalArgumentException("Invalid mode");
        synchronized (storage) {
            User user = activeActor(actor);
            var tree = storage.hierarchy();
            Fcb target = tree.resolveAuthorized(cwd, path, FOLLOW_FINAL_LINK, user).resource();
            if (user.uid() != 0 && target.owner() != user.uid()) throw denied();
            commitAttributes(List.of(withAttributes(target, mode, target.owner(), target.group())));
        }
    }

    /**
     * Cambia el propietario tras verificar privilegios y protecciones. Sólo root puede cambiar el
     * propietario. Opera sobre el link y prevalida todo el subárbol para detectar recursos
     * protegidos.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param username nombre de cuenta
     * @param path ruta virtual del recurso
     * @param recursive indica si se incluyen descendientes
     * @throws IOException si falla la operación de entrada o salida
     */
    public void changeOwner(Actor actor, int cwd, String username, String path, boolean recursive)
            throws IOException {
        synchronized (storage) {
            Caller caller = caller(actor);
            User user = caller.user();
            if (user.uid() != 0) throw denied();
            User owner = userNamed(caller.identities(), username);
            var tree = storage.hierarchy();
            var protectedIds = protectedIds(caller.identities());
            var updated = new ArrayList<Fcb>();
            for (Fcb fcb : affected(tree, user, cwd, path, recursive)) {
                if (protectedIds.contains(fcb.id())) throw new ProtectedResource();
                updated.add(withAttributes(fcb, fcb.mode(), owner.uid(), fcb.group()));
            }
            commitAttributes(updated);
        }
    }

    /**
     * Cambia el grupo tras verificar las reglas de pertenencia. Root puede elegir cualquier grupo
     * activo. El propietario debe poseer cada recurso y pertenecer al grupo elegido. Se preserva el
     * grupo fijo de /, /root y /user.
     *
     * @param actor identidad autenticada del solicitante
     * @param cwd identificador del directorio de trabajo
     * @param groupName nombre del grupo
     * @param path ruta virtual del recurso
     * @param recursive indica si se incluyen descendientes
     * @throws IOException si falla la operación de entrada o salida
     */
    public void changeGroup(Actor actor, int cwd, String groupName, String path, boolean recursive)
            throws IOException {
        synchronized (storage) {
            Caller caller = caller(actor);
            User user = caller.user();
            Group group = groupNamed(caller.identities(), groupName);
            boolean root = user.uid() == 0;
            if (!root && group.gid() != user.gid() && group.gid() != 1) throw denied();
            var tree = storage.hierarchy();
            var updated = new ArrayList<Fcb>();
            for (Fcb fcb : affected(tree, user, cwd, path, recursive)) {
                if (!root && fcb.owner() != user.uid()) throw denied();
                if (fcb.id() <= 2) throw new ProtectedResource();
                updated.add(withAttributes(fcb, fcb.mode(), fcb.owner(), group.gid()));
            }
            commitAttributes(updated);
        }
    }

    /**
     * Reúne los recursos afectados sin seguir links durante la recursión. Incluye el recurso mismo y
     * sus descendientes si se pidió recursión. No sigue links.
     *
     * @param tree vista de la jerarquía de directorios
     * @param user usuario cuyos permisos se evalúan
     * @param cwd identificador del directorio de trabajo
     * @param path ruta virtual del recurso
     * @param recursive indica si se incluyen descendientes
     * @return registros afectados
     */
    private static List<Fcb> affected(DirectoryHierarchy tree, User user, int cwd, String path, boolean recursive) {
        Fcb start = tree.resolveAuthorized(cwd, path, NO_FOLLOW_FINAL_LINK, user).resource();
        var result = new ArrayList<Fcb>();
        var pending = new ArrayDeque<Fcb>();
        pending.push(start);
        while (!pending.isEmpty()) {
            Fcb fcb = pending.pop();
            result.add(fcb);
            if (!recursive || fcb.type() != Fcb.Type.DIRECTORY) continue;
            // Enumerar exige Read y atravesar exige Execute.
            user.require(fcb, 5);
            for (DirectoryEntry entry : tree.entries(fcb.id())) pending.push(tree.active(entry.child()));
        }
        return result;
    }

    /**
     * Construye el FCB con los atributos actualizados.
     *
     * @param fcb registro del recurso
     * @param mode máscara de permisos de propietario y grupo
     * @param owner propietario del recurso
     * @param group grupo asociado
     * @return FCB del recurso
     */
    private static Fcb withAttributes(Fcb fcb, int mode, int owner, int group) {
        // Una modificación exclusiva de metadata conserva el timestamp de contenido.
        return new Fcb(fcb.type(), mode, fcb.id(), owner, group, fcb.parent(), fcb.firstIndex(), fcb.size(),
                fcb.created(), fcb.modified());
    }

    /**
     * Confirma juntos los cambios de atributos preparados. Prepara los FCB en una transacción y
     * confirma tras validar el estado candidato.
     *
     * @param updated registros con los atributos nuevos
     * @throws IOException si falla la operación de entrada o salida
     */
    private void commitAttributes(List<Fcb> updated) throws IOException {
        try (var tx = storage.begin()) {
            for (Fcb fcb : updated) tx.record(fcb.id(), fcb);
            tx.identities().validate(tx.hierarchy());
            tx.commit();
        }
    }

    /**
     * Busca un usuario activo por su nombre.
     *
     * @param ids catálogo de usuarios y grupos
     * @param name nombre exacto que se procesa
     * @return registro del usuario
     */
    private static User userNamed(IdentityCatalog ids, String name) {
        for (User u : ids.users) if (u != null && u.name().equals(name)) return u;
        throw new DirectoryHierarchy.MissingEntry();
    }

    /**
     * Busca un grupo activo por su nombre.
     *
     * @param ids catálogo de usuarios y grupos
     * @param name nombre exacto que se procesa
     * @return registro del grupo
     */
    private static Group groupNamed(IdentityCatalog ids, String name) {
        for (Group g : ids.groups) if (g != null && g.name().equals(name)) return g;
        throw new DirectoryHierarchy.MissingEntry();
    }

    /**
     * Cierra el File System y su autoridad de almacenamiento.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
    @Override public void close() throws IOException { storage.close(); }
}
