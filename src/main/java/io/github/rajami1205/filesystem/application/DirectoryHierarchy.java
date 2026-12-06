/*
 * Construye la vista de entradas y FCB utilizada por IndexedStorage. Resuelve rutas virtuales y
 * valida el árbol candidato bajo la exclusión de la operación.
 */
package io.github.rajami1205.filesystem.application;

import io.github.rajami1205.filesystem.infrastructure.disk.DirectoryCodec;
import io.github.rajami1205.filesystem.infrastructure.disk.IndexedLayout;
import io.github.rajami1205.filesystem.model.disk.*;
import io.github.rajami1205.filesystem.model.identity.Identity.User;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Vista estructural de una operación, construida bajo la exclusión de IndexedStorage. */
final class DirectoryHierarchy {
    enum Mode { FOLLOW_FINAL_LINK, NO_FOLLOW_FINAL_LINK, RESOLVE_PARENT }
    record Resolution(Fcb resource, String finalName) {}
    private record Visit(int id, int pathBytes) {}

    /** Límite de links que puede seguir una resolución antes de declarar un ciclo. */
    static final int MAX_LINK_RESOLUTIONS = 40;

    final Fcb[] records;
    private final Map<Integer, List<DirectoryEntry>> directories = new HashMap<>();
    private final Map<Integer, String> linkTargets = new HashMap<>();

    /**
     * Asocia el acceso al contenido con la geometría del árbol.
     *
     * @param layout acceso a la tabla FCB y las cadenas de índices
     * @param g geometría del Virtual Disk
     * @param bitmap mapa de asignación de los bloques globales
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalStateException si el estado actual impide completar la operación
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    DirectoryHierarchy(IndexedLayout layout, DiskGeometry g, AllocationBitmap bitmap) throws IOException {
        records = layout.records();
        if (records[0] == null) throw new IllegalStateException("Directory hierarchy has no initialized root");
        if (records[0].group() != 1)
            throw new IllegalArgumentException("Invalid root attributes");
        // Sólo se decodifican directorios alcanzables. Incluso con un árbol corrupto se detecta
        // la referencia inválida o duplicada antes de retener más de una entrada válida por slot.
        var directoryBlocks = new BitSet();
        walk(dir -> {
            int length = DirectoryCodec.checkedSize(dir.size(), g);
            var chain = layout.traverse(dir, bitmap, directoryBlocks);
            var entries = DirectoryCodec.decode(layout.read(chain, 0, length), g);
            directories.put(dir.id(), entries);
            return entries;
        });
        // Aquí todo FCB activo es alcanzable y cada destino se decodifica una sola vez.
        for (Fcb fcb : records) {
            if (fcb == null || fcb.type() != Fcb.Type.SYMBOLIC_LINK) continue;
            if (fcb.size() < 1 || fcb.size() > 4096) throw new IllegalArgumentException("Invalid link size");
            var chain = layout.traverse(fcb, bitmap, directoryBlocks);
            setLinkTarget(fcb.id(), layout.read(chain, 0, (int) fcb.size()));
        }
    }

    /**
     * Configura la lectura del destino de un symbolic link. El payload del link debe contener entre 1
     * y 4096 bytes de UTF-8 estricto.
     *
     * @param id identificador que se consulta
     * @param content contenido del recurso en bytes
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    void setLinkTarget(int id, byte[] content) {
        if (content.length < 1 || content.length > 4096) throw new IllegalArgumentException("Invalid link size");
        try {
            String target = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(content))
                    .toString();
            linkTargets.put(id, target);
        } catch (CharacterCodingException malformed) {
            throw new IllegalArgumentException("Invalid link target encoding");
        }
    }

    /**
     * Obtiene el texto de destino almacenado en el link.
     *
     * @param id identificador que se consulta
     * @return el texto de destino almacenado en el link
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    String linkTarget(int id) {
        String target = linkTargets.get(id);
        if (target == null) throw new IllegalArgumentException("Not a symbolic link");
        return target;
    }

    @FunctionalInterface
    private interface Entries {
        /**
         * Proporciona las entradas del directorio al recorrido.
         *
         * @param directory directorio del recorrido
         * @return entradas del directorio
         * @throws IOException si falla la operación de entrada o salida
         */
        List<DirectoryEntry> of(Fcb directory) throws IOException; }

    /**
     * Valida las relaciones del árbol candidato antes de publicarlo.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
    void validateCandidate() throws IOException { walk(dir -> entries(dir.id())); }

    /**
     * Recorre el árbol comprobando entradas, padres y alcanzabilidad.
     *
     * @param source origen de la operación
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    private void walk(Entries source) throws IOException {
        var pending = new ArrayDeque<Visit>();
        var visited = new BitSet(records.length);
        visited.set(0);
        pending.push(new Visit(0, 1));
        while (!pending.isEmpty()) {
            Visit visit = pending.pop();
            Fcb parent = records[visit.id()];
            if (parent.type() != Fcb.Type.DIRECTORY) continue;
            for (DirectoryEntry entry : source.of(parent)) {
                Fcb child = active(entry.child());
                if (child.parent() != parent.id() || visited.get(child.id()))
                    throw new IllegalArgumentException("Invalid parent or duplicate incoming directory entry");
                visited.set(child.id());
                int bytes = childLength(visit.pathBytes(), entry.name());
                pending.push(new Visit(child.id(), bytes));
            }
        }
        for (Fcb fcb : records)
            if (fcb != null && !visited.get(fcb.id())) throw new IllegalArgumentException("Unreachable FCB");
    }

    /**
     * Calcula la longitud UTF-8 de la ruta del hijo.
     *
     * @param parentBytes longitud UTF-8 de la ruta del padre
     * @param name nombre exacto que se procesa
     * @return la longitud UTF-8 de la ruta del hijo
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    private static int childLength(int parentBytes, String name) {
        int prefix = parentBytes == 1 ? 1 : Math.addExact(parentBytes, 1);
        int bytes = Math.addExact(prefix, DirectoryEntry.utf8Length(name, 255));
        if (bytes > 4096) throw new IllegalArgumentException("Absolute path exceeds 4096 bytes");
        return bytes;
    }

    /**
     * Obtiene el FCB activo indicado.
     *
     * @param id identificador que se consulta
     * @return FCB del recurso
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    Fcb active(int id) {
        if (id < 0 || id >= records.length || records[id] == null)
            throw new IllegalArgumentException("Invalid or free FCB");
        return records[id];
    }

    /**
     * Consulta las entradas del directorio cargadas en la vista estructural.
     *
     * @param id identificador que se consulta
     * @return entradas del directorio
     */
    List<DirectoryEntry> entries(int id) {
        requireDirectory(active(id));
        return directories.get(id);
    }

    /**
     * Exige que el recurso sea un directorio. Los links sólo pueden apuntar a archivos regulares y no
     * se atraviesan como directorios.
     *
     * @param fcb registro del recurso
     * @throws InvalidType si el tipo impide continuar el recorrido
     */
    private static void requireDirectory(Fcb fcb) {
        if (fcb.type() != Fcb.Type.DIRECTORY) throw new InvalidType();
    }

    /**
     * Incorpora un recurso y su entrada al árbol candidato.
     *
     * @param child identificador del FCB hijo
     * @param entry entrada que participa en la operación
     * @throws AlreadyExists si el nombre ya tiene una entrada
     */
    void add(Fcb child, DirectoryEntry entry) {
        List<DirectoryEntry> siblings = entries(child.parent());
        childLength(DirectoryEntry.utf8Length(path(child.parent()), 4096), entry.name());
        if (siblings.stream().anyMatch(e -> e.name().equals(entry.name())))
            throw new AlreadyExists();
        siblings.add(entry);
        records[child.id()] = child;
        if (child.type() == Fcb.Type.DIRECTORY) directories.put(child.id(), new ArrayList<>());
    }

    /**
     * Busca una entrada por nombre exacto.
     *
     * @param parent directorio padre
     * @param name nombre exacto que se procesa
     * @return entrada del directorio
     * @throws MissingEntry si falta la entrada requerida
     */
    DirectoryEntry lookup(int parent, String name) {
        DirectoryEntry.validateName(name);
        for (var entry : entries(parent)) if (entry.name().equals(name)) return entry;
        throw new MissingEntry();
    }

    static final class MissingEntry extends IllegalArgumentException {
        /** Indica que falta la entrada solicitada. */
        MissingEntry() { super("Missing directory entry"); }
    }
    static final class InvalidType extends IllegalArgumentException {
        /** Indica que el tipo del recurso impide el recorrido. */
        InvalidType() { super("Invalid resource type"); }
    }
    static final class AlreadyExists extends IllegalArgumentException {
        /** Indica que el nombre ya está ocupado. */
        AlreadyExists() { super("Duplicate directory name"); }
    }
    static final class NotEmpty extends IllegalArgumentException {
        /** Indica que el directorio todavía contiene entradas. */
        NotEmpty() { super("Nonempty directory"); }
    }
    static final class DanglingLink extends IllegalArgumentException {
        /** Indica que ya no existe el destino del link. */
        DanglingLink() { super("Symbolic link target does not exist"); }
    }
    static final class LinkLoop extends IllegalArgumentException {
        /** Indica un ciclo o exceso de resoluciones de links. */
        LinkLoop() { super("Too many symbolic link resolutions"); }
    }

    /**
     * Retira la entrada indicada conservando el orden restante.
     *
     * @param parent directorio padre
     * @param entry entrada que participa en la operación
     * @throws NotEmpty si el directorio contiene entradas
     */
    void remove(int parent, DirectoryEntry entry) {
        Fcb child = active(entry.child());
        if (child.type() == Fcb.Type.DIRECTORY && !entries(child.id()).isEmpty())
            throw new NotEmpty();
        entries(parent).remove(entry);
        records[child.id()] = null;
        directories.remove(child.id());
        linkTargets.remove(child.id());
    }

    /**
     * Prepara el traslado de una entrada entre directorios. Vincula la entrada con su nuevo padre y
     * nombre conservando FCB y contenido.
     *
     * @param oldParent padre anterior del recurso
     * @param entry entrada que participa en la operación
     * @param moved FCB trasladado
     * @param name nombre exacto que se procesa
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     * @throws AlreadyExists si el nombre ya tiene una entrada
     */
    void move(int oldParent, DirectoryEntry entry, Fcb moved, String name) {
        DirectoryEntry.validateName(name);
        Fcb ancestor = active(moved.parent());
        while (true) {
            if (ancestor.id() == moved.id())
                throw new IllegalArgumentException("Cannot move a directory into itself or a descendant");
            if (ancestor.id() == 0) break;
            ancestor = active(ancestor.parent());
        }
        List<DirectoryEntry> siblings = entries(moved.parent());
        if (siblings.stream().anyMatch(e -> e.name().equals(name))) throw new AlreadyExists();
        entries(oldParent).remove(entry);
        siblings.add(new DirectoryEntry(moved.id(), name));
        records[moved.id()] = moved;
    }

    /**
     * Reconstruye la ruta absoluta siguiendo las relaciones de parentesco.
     *
     * @param id identificador que se consulta
     * @return la ruta absoluta siguiendo las relaciones de parentesco
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    String path(int id) {
        var names = new ArrayDeque<String>();
        var seen = new BitSet(records.length);
        Fcb child = active(id);
        int bytes = 1;
        while (child.id() != 0) {
            if (seen.get(child.id())) throw new IllegalArgumentException("Parent cycle");
            seen.set(child.id());
            String name = null;
            for (var entry : entries(child.parent())) {
                if (entry.child() == child.id()) {
                    if (name != null) throw new IllegalArgumentException("Duplicate parent entry");
                    name = entry.name();
                }
            }
            if (name == null) throw new IllegalArgumentException("Missing parent entry");
            bytes = childLength(bytes, name);
            names.addFirst(name);
            child = active(child.parent());
        }
        return "/" + String.join("/", names);
    }

    /**
     * Resuelve la ruta desde root o el CWD indicado.
     *
     * @param cwd identificador del directorio de trabajo
     * @param path ruta virtual del recurso
     * @param mode modo aplicable a la operación
     * @return recurso resuelto y nombre final cuando corresponde
     */
    Resolution resolve(int cwd, String path, Mode mode) {
        return traverse(cwd, path, mode, null);
    }

    /**
     * Resuelve la ruta aplicando las comprobaciones de acceso del Actor.
     *
     * @param cwd identificador del directorio de trabajo
     * @param path ruta virtual del recurso
     * @param mode modo aplicable a la operación
     * @param actor identidad autenticada del solicitante
     * @return recurso resuelto y nombre final cuando corresponde
     */
    Resolution resolveAuthorized(int cwd, String path, Mode mode, User actor) {
        return traverse(cwd, path, mode, Objects.requireNonNull(actor));
    }

    /**
     * Consume los componentes en orden y aplica el tratamiento del link final.
     *
     * @param cwd identificador del directorio de trabajo
     * @param path ruta virtual del recurso
     * @param mode modo aplicable a la operación
     * @param actor identidad autenticada del solicitante
     * @return recurso resuelto y nombre final cuando corresponde
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     * @throws SecurityException si el Actor carece del acceso requerido
     */
    private Resolution traverse(int cwd, String path, Mode mode, User actor) {
        Objects.requireNonNull(mode);
        if (DirectoryEntry.utf8Length(path, 4096) == 0) throw new IllegalArgumentException("Empty path");
        boolean trailing = path.endsWith("/");
        if (mode == Mode.RESOLVE_PARENT && trailing) throw new IllegalArgumentException("Expected final name");
        boolean absolute = path.startsWith("/");
        if (!absolute && actor != null && (cwd < 0 || cwd >= records.length || records[cwd] == null))
            throw new SecurityException("Access denied");
        Fcb current = active(absolute ? 0 : cwd);
        if (actor != null) {
            Fcb ancestor = current;
            while (true) {
                actor.require(ancestor, 1);
                if (ancestor.id() == 0) break;
                ancestor = active(ancestor.parent());
            }
        }
        requireDirectory(current);
        var lengths = new ArrayDeque<Integer>();
        lengths.push(1);
        for (String name : path(current.id()).split("/"))
            if (!name.isEmpty()) lengths.push(childLength(lengths.peek(), name));
        String[] parts = path.split("/+");
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty()) continue;
            if (actor != null) actor.require(current, 1);
            requireDirectory(current);
            if (mode == Mode.RESOLVE_PARENT && i == parts.length - 1) {
                DirectoryEntry.validateName(part);
                childLength(lengths.peek(), part);
                return new Resolution(current, part);
            }
            if (part.equals(".")) continue;
            if (part.equals("..")) {
                if (current.id() != 0) lengths.pop();
                current = active(current.parent());
            } else {
                var entry = lookup(current.id(), part);
                lengths.push(childLength(lengths.peek(), part));
                current = active(entry.child());
            }
        }
        if (trailing) {
            if (actor != null) actor.require(current, 1);
            requireDirectory(current);
        }
        if (mode == Mode.FOLLOW_FINAL_LINK && current.type() == Fcb.Type.SYMBOLIC_LINK)
            current = follow(current, actor);
        return new Resolution(current, null);
    }

    /**
     * Continúa la resolución a partir del destino del symbolic link. Resuelve el link final desde su
     * propio directorio si el destino es relativo. Aplica los permisos de recorrido del Actor en cada
     * paso.
     *
     * @param link symbolic link que se resuelve
     * @param actor identidad autenticada del solicitante
     * @return FCB del recurso
     * @throws LinkLoop si la cadena de links contiene un ciclo o supera el límite
     * @throws DanglingLink si falta el destino del symbolic link
     * @throws InvalidType si el tipo impide continuar el recorrido
     */
    private Fcb follow(Fcb link, User actor) {
        var seen = new BitSet(records.length);
        Fcb current = link;
        while (current.type() == Fcb.Type.SYMBOLIC_LINK) {
            if (seen.get(current.id()) || seen.cardinality() >= MAX_LINK_RESOLUTIONS) throw new LinkLoop();
            seen.set(current.id());
            try {
                current = traverse(current.parent(), linkTarget(current.id()), Mode.NO_FOLLOW_FINAL_LINK, actor).resource();
            } catch (MissingEntry missing) {
                throw new DanglingLink();
            }
        }
        // Si un directorio reemplazó al destino original, se rechaza el recorrido.
        if (current.type() != Fcb.Type.FILE) throw new InvalidType();
        return current;
    }
}
