/*
 * Coordina Chained Indexed Allocation, registros FCB y Allocation Bitmap sobre un Virtual Disk
 * exclusivo. Prepara cambios por bloque y controla Commit, Rollback y FAULTED.
 */
package io.github.rajami1205.filesystem.application;

import io.github.rajami1205.filesystem.infrastructure.disk.IndexedLayout;
import io.github.rajami1205.filesystem.infrastructure.disk.DirectoryCodec;
import io.github.rajami1205.filesystem.infrastructure.disk.IndexedLayout.Chain;
import io.github.rajami1205.filesystem.infrastructure.disk.StorageCodec;
import io.github.rajami1205.filesystem.infrastructure.disk.VirtualDisk;
import io.github.rajami1205.filesystem.model.disk.*;
import io.github.rajami1205.filesystem.infrastructure.disk.IdentityCodec;
import io.github.rajami1205.filesystem.model.identity.Credential;
import io.github.rajami1205.filesystem.model.identity.Identity.Group;
import io.github.rajami1205.filesystem.model.identity.Identity.User;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.*;

/** Autoridad exclusiva de las operaciones D02. El dispositivo físico permanece encapsulado. */
public final class IndexedStorage implements AutoCloseable {
    private final VirtualDisk disk;
    private final DiskGeometry g;
    private final IndexedLayout layout;
    private final Clock clock;
    private final Completion completion;
    private boolean faulted;
    private boolean closed;

    enum Step { WRITE, FLUSH, RESTORE, RESTORE_FLUSH, BOOTSTRAP_PERSISTED, CREDENTIAL_SNAPSHOT }
    @FunctionalInterface
    interface Completion {
        /**
         * Notifica el paso físico a la instrumentación de pruebas.
         *
         * @param step etapa de la operación física
         * @throws IOException si falla la operación de entrada o salida
         */
        void after(Step step) throws IOException; }

    /**
     * Abre la autoridad y comprueba la integridad física.
     *
     * @param path ruta de la imagen en el host
     * @return autoridad de almacenamiento exclusiva
     * @throws IOException si falla la operación de entrada o salida
     */
    public static IndexedStorage open(Path path) throws IOException {
        return open(path, Clock.systemUTC(), step -> {});
    }

    /**
     * Abre la autoridad con la coordinación indicada.
     *
     * @param path ruta de la imagen en el host
     * @param clock reloj para los timestamps
     * @param completion observador de los pasos físicos
     * @return autoridad de almacenamiento exclusiva
     * @throws IOException si falla la operación de entrada o salida
     */
    static IndexedStorage open(Path path, Clock clock, Completion completion) throws IOException {
        VirtualDisk disk = VirtualDisk.open(path);
        try {
            IndexedStorage storage = new IndexedStorage(disk, clock, completion);
            storage.inspect();
            return storage;
        } catch (IOException | RuntimeException e) {
            try { disk.close(); } catch (IOException close) { e.addSuppressed(close); }
            throw e;
        }
    }

    /**
     * Crea la imagen estructural con estado INCOMPLETE.
     *
     * @param path ruta de la imagen en el host
     * @param geometry geometría validada del disco
     * @param volume nombre del volumen
     * @param completion observador de los pasos físicos
     * @return autoridad de almacenamiento exclusiva
     * @throws IOException si falla la operación de entrada o salida
     */
    static IndexedStorage createIncomplete(Path path, DiskGeometry geometry, String volume, Completion completion)
            throws IOException {
        Objects.requireNonNull(completion);
        return new IndexedStorage(VirtualDisk.create(path, geometry, volume), Clock.systemUTC(), completion);
    }

    /**
     * Vincula la autoridad al Virtual Disk y a su reloj.
     *
     * @param disk imagen del Virtual Disk
     * @param clock reloj para los timestamps
     * @param completion observador de los pasos físicos
     */
    private IndexedStorage(VirtualDisk disk, Clock clock, Completion completion) {
        this.disk = disk;
        this.clock = Objects.requireNonNull(clock);
        this.completion = Objects.requireNonNull(completion);
        g = disk.geometry();
        layout = new IndexedLayout(disk);
    }

    /**
     * Rechaza operaciones sobre almacenamiento cerrado o FAULTED.
     *
     * @throws IllegalStateException si el estado actual impide completar la operación
     */
    void ready() {
        if (closed || faulted) throw new IllegalStateException(closed ? "Closed" : "FAULTED");
    }

    /**
     * Obtiene el instante de la operación en milisegundos.
     *
     * @return el instante de la operación en milisegundos
     */
    long now() { return clock.millis(); }

    /**
     * Registra la finalización de una operación.
     *
     * @param step etapa de la operación física
     * @throws IOException si falla la operación de entrada o salida
     */
    void completed(Step step) throws IOException { completion.after(step); }

    /**
     * Inicia la preparación de cambios bajo exclusión.
     *
     * @return transacción para preparar cambios
     */
    Transaction begin() {
        ready();
        return new Transaction();
    }

    /**
     * Consulta el estado de formato del volumen.
     *
     * @return true si el volumen figura como FORMATTED
     * @throws IOException si falla la operación de entrada o salida
     */
    boolean formatted() throws IOException { return disk.formatted(); }

    /**
     * Obtiene la identidad del propietario del disco.
     *
     * @return identidad del propietario del volumen
     * @throws IOException si falla la operación de entrada o salida
     */
    VirtualDisk.Owner owner() throws IOException { return disk.owner(); }
    /**
     * Consulta si un Rollback fallido dejó la autoridad FAULTED.
     *
     * @return true si el almacenamiento se encuentra FAULTED
     */
    synchronized boolean faulted() { return faulted; }

    private long revision;
    /**
     * Obtiene la revisión visible del almacenamiento.
     *
     * @return la revisión visible del almacenamiento
     */
    synchronized long revision() { return revision; }

    /**
     * Publica FORMATTED mediante un Commit del Superblock. Un Rollback fallido deja el resultado indeterminado.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
    void publishFormat() throws IOException {
        try (var tx = begin()) {
            VirtualDisk.prepareSuperblockPublication(tx.edit(1));
            try { tx.commit(); }
            catch (IOException | RuntimeException failure) {
                if (faulted) failure.addSuppressed(new IndeterminateFormat("Persisted format status indeterminate", null));
                throw failure;
            }
        }
    }

    static final class IndeterminateFormat extends IOException {
        /**
         * Describe el fallo de almacenamiento y conserva su causa.
         *
         * @param message detalle del fallo
         * @param cause causa original
         */
        IndeterminateFormat(String message, Throwable cause) { super(message, cause); }
    }

    /**
     * Valida la asignación física y obtiene su contabilidad.
     *
     * @return contabilidad física de los bloques
     * @throws IOException si falla la operación de entrada o salida
     */
    public synchronized IndexedLayout.DiskUsage inspect() throws IOException {
        ready();
        return layout.inspect(disk.readBitmap());
    }

    /**
     * Lee el registro del slot FCB indicado.
     *
     * @param slot posición del registro en la tabla
     * @return FCB del recurso
     * @throws IOException si falla la operación de entrada o salida
     */
    public synchronized Fcb record(int slot) throws IOException {
        ready();
        return layout.active(slot);
    }

    /**
     * Crea un FCB vacío en un slot ordinario.
     *
     * @param type tipo que selecciona la operación
     * @param mode máscara de permisos de propietario y grupo
     * @param owner propietario del recurso
     * @param group grupo asociado
     * @param parent directorio padre
     * @return FCB del recurso
     * @throws IOException si falla la operación de entrada o salida
     */
    public synchronized Fcb create(Fcb.Type type, int mode, int owner, int group, int parent) throws IOException {
        ready();
        int id = layout.freeSlot();
        long time = clock.millis();
        Fcb record = new Fcb(type, mode, id, owner, group, parent, -1, 0, time, time);
        record.validate(g, id);
        var tx = new Transaction();
        tx.record(id, record);
        tx.commit();
        return record;
    }

    /**
     * Lee un rango limitado por la longitud lógica.
     *
     * @param slot posición del registro en la tabla
     * @param offset desplazamiento inicial en bytes
     * @param length longitud solicitada
     * @return bytes del tramo solicitado
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public synchronized byte[] read(int slot, long offset, int length) throws IOException {
        Fcb fcb = record(slot);
        if (offset < 0 || length < 0 || offset > fcb.size() || length > fcb.size() - offset)
            throw new IllegalArgumentException("Range outside logical content");
        return layout.read(layout.traverse(fcb, disk.readBitmap(), new BitSet()), offset, length);
    }

    public record ResourceUsage(long logicalBytes, int dataBlocks, int indexBlocks, long allocatedBytes,
                                long internalFragmentation, long indexOverhead) {}

    /**
     * Calcula el uso físico del contenido del FCB.
     *
     * @param slot posición del registro en la tabla
     * @return contabilidad del recurso
     * @throws IOException si falla la operación de entrada o salida
     */
    public synchronized ResourceUsage usage(int slot) throws IOException {
        Fcb fcb = record(slot);
        Chain chain = layout.traverse(fcb, disk.readBitmap(), new BitSet());
        long data = (long) chain.data().size() * g.blockSize();
        long overhead = (long) chain.indices().size() * g.blockSize();
        return new ResourceUsage(fcb.size(), chain.data().size(), chain.indices().size(), data + overhead,
                data - fcb.size(), overhead);
    }

    /**
     * Obtiene el estado de la Allocation Bitmap. Geometría del disco utilizada por infoFS.
     *
     * @return mapa de asignación
     * @throws IOException si falla la operación de entrada o salida
     */
    AllocationBitmap bitmap() throws IOException { return disk.readBitmap(); }
    /**
     * Recorre la cadena de índices del recurso.
     *
     * @param fcb registro del recurso
     * @param bitmap mapa de asignación de los bloques globales
     * @return cadena de índices y datos
     * @throws IOException si falla la operación de entrada o salida
     */
    Chain chain(Fcb fcb, AllocationBitmap bitmap) throws IOException {
        return layout.traverse(fcb, bitmap, new BitSet());
    }

    /**
     * Lee los bytes solicitados para inspección.
     *
     * @param id identificador que se consulta
     * @param bitmap mapa de asignación de los bloques globales
     * @return bytes del tramo solicitado
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    byte[] inspectionBytes(int id, AllocationBitmap bitmap) throws IOException {
        if (id < 0 || id >= g.totalBlocks()) throw new IllegalArgumentException("Bloque inválido");
        // Oculta bloques completos de credenciales y evita leer residuos en bloques libres.
        if (!bitmap.occupied(id) || id >= g.userStart() && id < g.groupStart()) return new byte[0];
        return disk.readBlock(id);
    }

    /**
     * Obtiene la geometría que gobierna el direccionamiento.
     *
     * @return geometría del volumen
     */
    DiskGeometry geometry() { return g; }

    /**
     * Elimina el recurso dentro de una transacción.
     *
     * @param slot posición del registro en la tabla
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public synchronized void delete(int slot) throws IOException {
        ready();
        if (slot == 0) throw new IllegalArgumentException("Permanent root slot");
        Fcb old = record(slot);
        var tx = new Transaction();
        prepareDelete(old, tx);
        tx.commit();
    }

    /**
     * Prepara la liberación de la cadena y del slot.
     *
     * @param old registro anterior al cambio
     * @param tx transacción que acumula los cambios
     * @throws IOException si falla la operación de entrada o salida
     */
    private void prepareDelete(Fcb old, Transaction tx) throws IOException {
        AllocationBitmap bitmap = tx.allocation();
        Chain chain = tx.view.traverse(old, bitmap, new BitSet());
        var released = new ArrayList<>(chain.indices());
        released.addAll(chain.data());
        tx.bitmap(bitmap.release(released), released);
        tx.record(old.id(), null);
    }

    /**
     * Reemplaza el contenido mediante un único Commit.
     *
     * @param slot posición del registro en la tabla
     * @param content contenido del recurso en bytes
     * @throws IOException si falla la operación de entrada o salida
     */
    public synchronized void replace(int slot, byte[] content) throws IOException {
        Fcb old = record(slot);
        var tx = new Transaction();
        prepareReplacement(old, content, clock.millis(), tx);
        tx.commit();
    }

    /**
     * Prepara datos, índices y FCB conservando los prefijos aprovechables.
     *
     * @param old registro anterior al cambio
     * @param content contenido del recurso en bytes
     * @param time instante compartido por la operación
     * @param tx transacción que acumula los cambios
     * @throws IOException si falla la operación de entrada o salida
     */
    private void prepareReplacement(Fcb old, byte[] content, long time, Transaction tx) throws IOException {
        int size = g.blockSize();
        int perIndex = IndexBlock.capacity(g);
        int dataCount = Math.ceilDiv(content.length, size);
        int indexCount = Math.ceilDiv(dataCount, perIndex);
        // Cada reemplazo prepara todos los bloques de datos e índices resultantes y una página FCB.
        long requiredBlocks = Math.addExact(Math.addExact((long) dataCount, indexCount), 1L);
        tx.checkStagingBudget(requiredBlocks);
        Chain chain = prepareAllocation(old, indexCount, dataCount, tx);
        for (int i = 0; i < indexCount; i++) {
            int from = i * perIndex;
            int next = i + 1 == indexCount ? -1 : chain.indices().get(i + 1);
            IndexBlock index = new IndexBlock(next, chain.data().subList(from, Math.min(dataCount, from + perIndex)));
            StorageCodec.writeIndex(tx.edit(chain.indices().get(i)), index, g);
        }
        for (int i = 0; i < dataCount; i++) {
            byte[] target = tx.edit(chain.data().get(i));
            int from = i * size;
            int length = Math.min(size, content.length - from);
            System.arraycopy(content, from, target, 0, length);
            Arrays.fill(target, length, size, (byte) 0);
        }
        int first = indexCount == 0 ? -1 : chain.indices().getFirst();
        tx.record(old.id(), old.replace(first, content.length, time));
    }

    /**
     * Reserva o libera la diferencia respecto de la asignación anterior.
     *
     * @param old registro anterior al cambio
     * @param indexCount cantidad necesaria de index blocks
     * @param dataCount cantidad necesaria de bloques de datos
     * @param tx transacción que acumula los cambios
     * @return cadena de índices y datos
     * @throws IOException si falla la operación de entrada o salida
     */
    private Chain prepareAllocation(Fcb old, int indexCount, int dataCount, Transaction tx) throws IOException {
        AllocationBitmap bitmap = tx.allocation();
        Chain chain = tx.view.traverse(old, bitmap, new BitSet());
        int extraIndices = Math.max(0, indexCount - chain.indices().size());
        int extraData = Math.max(0, dataCount - chain.data().size());
        var reservation = bitmap.allocate(extraIndices + extraData);
        List<Integer> added = reservation.blocks();
        var released = new ArrayList<Integer>();
        resize(chain.indices(), indexCount, added.subList(0, extraIndices), released);
        resize(chain.data(), dataCount, added.subList(extraIndices, added.size()), released);
        AllocationBitmap candidate = reservation.bitmap().release(released);
        tx.bitmap(candidate, added);
        tx.bitmap(candidate, released);
        return chain;
    }

    /**
     * Ajusta la lista de bloques al tamaño requerido.
     *
     * @param blocks bloques considerados en la operación
     * @param count cantidad solicitada
     * @param added bloques recién reservados
     * @param released bloques liberados
     */
    private static void resize(List<Integer> blocks, int count, List<Integer> added, List<Integer> released) {
        if (count < blocks.size()) {
            List<Integer> tail = blocks.subList(count, blocks.size());
            released.addAll(tail);
            tail.clear();
        }
        blocks.addAll(added);
    }

    private record Change(int id, byte[] before, byte[] after) {}

    /**
     * Construye la vista del árbol sobre el estado vigente.
     *
     * @return vista del árbol de directorios
     * @throws IOException si falla la operación de entrada o salida
     */
    DirectoryHierarchy hierarchy() throws IOException {
        ready();
        return new DirectoryHierarchy(layout, g, disk.readBitmap());
    }

    /**
     * Verifica la integridad de la jerarquía.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
    synchronized void inspectHierarchy() throws IOException { hierarchy(); }

    /**
     * Resuelve una ruta virtual desde el CWD indicado.
     *
     * @param cwd identificador del directorio de trabajo
     * @param path ruta virtual del recurso
     * @param mode modo aplicable a la operación
     * @return recurso resuelto y nombre final cuando corresponde
     * @throws IOException si falla la operación de entrada o salida
     */
    synchronized DirectoryHierarchy.Resolution resolve(int cwd, String path, DirectoryHierarchy.Mode mode)
            throws IOException {
        return hierarchy().resolve(cwd, path, mode);
    }

    /**
     * Reconstruye la ruta absoluta del FCB.
     *
     * @param slot posición del registro en la tabla
     * @return la ruta absoluta del FCB
     * @throws IOException si falla la operación de entrada o salida
     */
    synchronized String absolutePath(int slot) throws IOException { return hierarchy().path(slot); }

    /**
     * Obtiene el nombre del volumen.
     *
     * @return nombre del volumen
     * @throws IOException si falla la operación de entrada o salida
     */
    synchronized String volume() throws IOException {
        ready();
        return disk.volume();
    }

    /**
     * Inicializa el directorio root en una transacción.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
    synchronized void initializeRoot() throws IOException {
        ready();
        var tx = new Transaction();
        prepareRoot(tx, clock.millis());
        tx.commit();
    }

    /**
     * Prepara el FCB reservado para root.
     *
     * @param tx transacción que acumula los cambios
     * @param time instante compartido por la operación
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalStateException si el estado actual impide completar la operación
     */
    void prepareRoot(Transaction tx, long time) throws IOException {
        for (Fcb record : tx.view.records())
            if (record != null) throw new IllegalStateException("Root preparation requires an empty FCB table");
        tx.record(0, new Fcb(Fcb.Type.DIRECTORY, 075, 0, 0, 1, 0, -1, 0, time, time));
    }

    /**
     * Crea el hijo y su entrada con un único Commit.
     *
     * @param parentId identificador del directorio padre
     * @param name nombre exacto que se procesa
     * @param type tipo que selecciona la operación
     * @param mode máscara de permisos de propietario y grupo
     * @param owner propietario del recurso
     * @param group grupo asociado
     * @param content contenido del recurso en bytes
     * @return FCB del recurso
     * @throws IOException si falla la operación de entrada o salida
     */
    synchronized Fcb linkChild(int parentId, String name, Fcb.Type type, int mode, int owner, int group,
                               byte[] content) throws IOException {
        DirectoryHierarchy tree = hierarchy();
        var tx = new Transaction();
        Fcb result = prepareChild(tx, tree, parentId, name, type, mode, owner, group, content, clock.millis());
        tx.commit();
        return result;
    }

    /**
     * Prepara el recurso y la entrada en el directorio padre.
     *
     * @param tx transacción que acumula los cambios
     * @param tree vista de la jerarquía de directorios
     * @param parentId identificador del directorio padre
     * @param name nombre exacto que se procesa
     * @param type tipo que selecciona la operación
     * @param mode máscara de permisos de propietario y grupo
     * @param owner propietario del recurso
     * @param group grupo asociado
     * @param content contenido del recurso en bytes
     * @param time instante compartido por la operación
     * @return FCB del recurso
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    Fcb prepareChild(Transaction tx, DirectoryHierarchy tree, int parentId, String name, Fcb.Type type,
                     int mode, int owner, int group, byte[] content, long time) throws IOException {
        Fcb parent = tree.active(parentId);
        if (type == Fcb.Type.DIRECTORY && content.length != 0)
            throw new IllegalArgumentException("New directory must be empty");
        int slot = tx.view.freeSlot();
        Fcb child = new Fcb(type, mode, slot, owner, group, parentId, -1, 0, time, time);
        child.validate(g, slot);
        if (type == Fcb.Type.SYMBOLIC_LINK) tree.setLinkTarget(slot, content);
        tree.add(child, new DirectoryEntry(slot, name));
        var entries = tree.entries(parentId);
        int parentSize = DirectoryCodec.encodedSize(entries);
        int tablePages = layout.tableBlock(slot) == layout.tableBlock(parentId) ? 1 : 2;
        long minimum = Math.addExact(Math.addExact(contentBlocks(parentSize), contentBlocks(content.length)), tablePages);
        tx.checkStagingBudget(minimum);
        prepareDirectory(parent, entries, time, tx);
        prepareReplacement(child, content, time, tx);
        tree.records[parentId] = tx.view.active(parentId);
        tree.records[slot] = tx.view.active(slot);
        tree.validateCandidate();
        return tree.records[slot];
    }

    /**
     * Retira el hijo y su entrada con un único Commit.
     *
     * @param parentId identificador del directorio padre
     * @param name nombre exacto que se procesa
     * @throws IOException si falla la operación de entrada o salida
     */
    synchronized void removeChild(int parentId, String name) throws IOException {
        DirectoryHierarchy tree = hierarchy();
        DirectoryEntry entry = tree.lookup(parentId, name);
        var tx = new Transaction();
        prepareRemove(tx, tree, parentId, entry, clock.millis());
        tree.validateCandidate();
        tx.commit();
    }

    /**
     * Prepara la eliminación del hijo y actualiza el padre candidato. El directorio ya debe estar
     * vacío en el árbol candidato. La eliminación recursiva prepara sus hijos en postorden dentro de
     * la misma transacción.
     *
     * @param tx transacción que acumula los cambios
     * @param tree vista de la jerarquía de directorios
     * @param parentId identificador del directorio padre
     * @param entry entrada que participa en la operación
     * @param time instante compartido por la operación
     * @throws IOException si falla la operación de entrada o salida
     */
    void prepareRemove(Transaction tx, DirectoryHierarchy tree, int parentId, DirectoryEntry entry, long time)
            throws IOException {
        tree.remove(parentId, entry);
        prepareDelete(tx.view.active(entry.child()), tx);
        prepareDirectory(tx.view.active(parentId), tree.entries(parentId), time, tx);
        tree.records[parentId] = tx.view.active(parentId);
    }

    /**
     * Prepara el movimiento y las entradas de los directorios afectados. El traslado prepara el
     * contenido de ambos directorios y el padre del FCB trasladado.
     *
     * @param tx transacción que acumula los cambios
     * @param tree vista de la jerarquía de directorios
     * @param oldParent padre anterior del recurso
     * @param entry entrada que participa en la operación
     * @param newParent directorio padre de destino
     * @param name nombre exacto que se procesa
     * @param time instante compartido por la operación
     * @throws IOException si falla la operación de entrada o salida
     */
    void prepareMove(Transaction tx, DirectoryHierarchy tree, int oldParent, DirectoryEntry entry,
                     int newParent, String name, long time) throws IOException {
        Fcb old = tx.view.active(entry.child());
        Fcb moved = new Fcb(old.type(), old.mode(), old.id(), old.owner(), old.group(), newParent,
                old.firstIndex(), old.size(), old.created(), old.modified());
        tree.move(oldParent, entry, moved, name);
        tx.record(moved.id(), moved);
        prepareDirectory(tx.view.active(oldParent), tree.entries(oldParent), time, tx);
        tree.records[oldParent] = tx.view.active(oldParent);
        if (newParent != oldParent) {
            prepareDirectory(tx.view.active(newParent), tree.entries(newParent), time, tx);
            tree.records[newParent] = tx.view.active(newParent);
        }
    }

    /**
     * Calcula los bloques de datos necesarios para la longitud lógica.
     *
     * @param bytes cantidad o contenido en bytes de la operación
     * @return bloques necesarios para el contenido
     */
    private long contentBlocks(int bytes) {
        long data = Math.ceilDiv((long) bytes, g.blockSize());
        return Math.addExact(data, Math.ceilDiv(data, IndexBlock.capacity(g)));
    }

    /**
     * Prepara el contenido codificado y el timestamp del directorio.
     *
     * @param parent directorio padre
     * @param entries entradas del directorio
     * @param time instante compartido por la operación
     * @param tx transacción que acumula los cambios
     * @throws IOException si falla la operación de entrada o salida
     */
    private void prepareDirectory(Fcb parent, List<DirectoryEntry> entries, long time, Transaction tx)
            throws IOException {
        tx.retainedBytes = DirectoryCodec.encodedSize(entries);
        tx.checkStagingBudget(Math.max(tx.changes.size(), contentBlocks((int) tx.retainedBytes) + 1));
        prepareReplacement(parent, DirectoryCodec.encode(entries, g), time, tx);
        tx.retainedBytes = 0;
    }

    final class Transaction implements AutoCloseable {
        private final Map<Integer, Change> changes = new LinkedHashMap<>();
        private final IndexedLayout view = new IndexedLayout(g, this::read);
        private long retainedBytes;
        private long credentialBytes;

        /**
         * Contabiliza las copias de credenciales retenidas por la operación.
         *
         * @param count cantidad solicitada
         */
        void retainCredentials(int count) {
            credentialBytes = Math.multiplyExact((long) count, Credential.SALT_BYTES + Credential.HASH_BYTES);
        }

        /**
         * Rechaza la preparación que exceda el presupuesto de staging.
         *
         * @param blocks bloques considerados en la operación
         * @throws CapacityExceeded si la capacidad disponible resulta insuficiente
         */
        private void checkStagingBudget(long blocks) {
            long extra = Math.addExact(retainedBytes, credentialBytes);
            long cost = Math.addExact(Math.multiplyExact(2L * g.blockSize(), blocks), extra);
            if (cost > 32L * 1024 * 1024) throw new CapacityExceeded("Transaction exceeds 32 MiB");
        }

        /**
         * Construye una vista del árbol sobre bloques preparados.
         *
         * @return vista del árbol de directorios
         * @throws IOException si falla la operación de entrada o salida
         */
        DirectoryHierarchy hierarchy() throws IOException {
            return new DirectoryHierarchy(view, g, allocation());
        }

        /**
         * Comprueba cadenas, bitmap y propiedad única de los bloques.
         *
         * @throws IOException si falla la operación de entrada o salida
         */
        void validatePhysical() throws IOException { view.inspect(allocation()); }

        /**
         * Lee el catálogo de identidades desde las tablas.
         *
         * @return catálogo de identidades
         * @throws IOException si falla la operación de entrada o salida
         */
        IdentityCatalog identities() throws IOException {
            var catalog = new IdentityCatalog();
            for (var table : IdentityCodec.Table.values()) {
                int slot = 0;
                while (slot < table.capacity) {
                    int block = table.block(g, slot);
                    byte[] page = read(block);
                    try {
                        int end = Math.min(table.capacity, slot + g.blockSize() / table.width);
                        while (slot < end) {
                            if (table == IdentityCodec.Table.USERS) catalog.users[slot] = IdentityCodec.user(g, page, slot);
                            else catalog.groups[slot] = IdentityCodec.group(g, page, slot);
                            slot++;
                        }
                    } finally {
                        if (table == IdentityCodec.Table.USERS && !changes.containsKey(block)) Arrays.fill(page, (byte) 0);
                    }
                }
            }
            return catalog;
        }

        /**
         * Lee las credenciales del slot solicitado.
         *
         * @param uid identificador del usuario
         * @return credencial con su propio material sensible
         * @throws IOException si falla la operación de entrada o salida
         */
        Credential credential(int uid) throws IOException {
            int block = IdentityCodec.Table.USERS.block(g, uid);
            byte[] page = read(block);
            try { return IdentityCodec.credential(g, page, uid); }
            finally { if (!changes.containsKey(block)) Arrays.fill(page, (byte) 0); }
        }

        /**
         * Prepara el registro de usuario con su credencial.
         *
         * @param value valor que se incorpora
         * @param credential credencial de autenticación
         * @throws IOException si falla la operación de entrada o salida
         */
        void user(User value, Credential credential) throws IOException {
            IdentityCodec.writeUser(g, edit(IdentityCodec.Table.USERS.block(g, value.uid())), value, credential);
        }

        /**
         * Prepara el registro del grupo en su página.
         *
         * @param value valor que se incorpora
         * @throws IOException si falla la operación de entrada o salida
         */
        void group(Group value) throws IOException {
            IdentityCodec.writeGroup(g, edit(IdentityCodec.Table.GROUPS.block(g, value.gid())), value);
        }

        /** Descarta las copias sensibles retenidas por la transacción. */
        @Override public void close() {
            for (var change : changes.values()) {
                if (change.id() >= g.userStart() && change.id() < g.groupStart()) {
                    Arrays.fill(change.before(), (byte) 0);
                    Arrays.fill(change.after(), (byte) 0);
                }
            }
            changes.clear();
        }

        /**
         * Consulta primero la versión preparada del bloque.
         *
         * @param id identificador que se consulta
         * @return bytes del tramo solicitado
         * @throws IOException si falla la operación de entrada o salida
         */
        private byte[] read(int id) throws IOException {
            Change staged = changes.get(id);
            return staged == null ? disk.readBlock(id) : staged.after();
        }

        /**
         * Obtiene la asignación candidata para la operación.
         *
         * @return mapa de asignación
         * @throws IOException si falla la operación de entrada o salida
         */
        AllocationBitmap allocation() throws IOException {
            // Las páginas del bitmap en staging contienen las reservas de todas las preparaciones de la operación.
            byte[] bytes = new byte[Math.toIntExact(g.bitmapRegionBytes())];
            for (int i = 0; i < g.bitmapBlocks(); i++)
                System.arraycopy(read(DiskGeometry.BITMAP_START + i), 0, bytes, i * g.blockSize(), g.blockSize());
            return AllocationBitmap.decode(g, bytes);
        }

        /**
         * Retiene una pareja de before image e imagen editable por bloque.
         *
         * @param id identificador que se consulta
         * @return imagen editable compartida por los cambios al mismo bloque
         * @throws IOException si falla la operación de entrada o salida
         */
        byte[] edit(int id) throws IOException {
            Change existing = changes.get(id);
            if (existing != null) return existing.after();
            checkStagingBudget(changes.size() + 1L);
            byte[] before = disk.readBlock(id);
            Change change = new Change(id, before, before.clone());
            changes.put(id, change);
            return change.after();
        }

        /**
         * Prepara el registro conservando los slots vecinos.
         *
         * @param slot posición del registro en la tabla
         * @param value valor que se incorpora
         * @throws IOException si falla la operación de entrada o salida
         */
        void record(int slot, Fcb value) throws IOException {
            StorageCodec.writeFcb(edit(layout.tableBlock(slot)), layout.position(slot), value);
        }

        /**
         * Prepara las páginas afectadas de la Allocation Bitmap.
         *
         * @param candidate estado candidato que se comprueba
         * @param ids identificadores que intervienen
         * @throws IOException si falla la operación de entrada o salida
         */
        void bitmap(AllocationBitmap candidate, List<Integer> ids) throws IOException {
            var pages = new BitSet();
            for (int id : ids) {
                int page = id / 8 / g.blockSize();
                if (!pages.get(page)) {
                    candidate.copyPage(page, edit(DiskGeometry.BITMAP_START + page));
                    pages.set(page);
                }
            }
        }

        /**
         * Registra cada intento de escritura antes de aplicarlo y hace flush antes de publicar.
         *
         * @throws IOException si falla la operación de entrada o salida
         */
        void commit() throws IOException {
            var attempted = new ArrayList<Change>(changes.size());
            try {
                for (Change change : changes.values()) {
                    attempted.add(change);
                    disk.writeBlock(change.id(), change.after());
                    completion.after(Step.WRITE);
                }
                disk.flush();
                revision++;
                completion.after(Step.FLUSH);
            } catch (IOException | RuntimeException primary) {
                for (Change change : attempted.reversed()) {
                    try {
                        disk.writeBlock(change.id(), change.before());
                        completion.after(Step.RESTORE);
                    } catch (IOException | RuntimeException secondary) { rollbackFailure(primary, secondary); }
                }
                try {
                    disk.flush();
                    completion.after(Step.RESTORE_FLUSH);
                } catch (IOException | RuntimeException secondary) { rollbackFailure(primary, secondary); }
                throw primary;
            }
        }

        /**
         * Conserva el fallo principal y marca FAULTED si falla la restauración.
         *
         * @param primary fallo principal
         * @param secondary fallo secundario de cleanup
         */
        private void rollbackFailure(Throwable primary, Throwable secondary) {
            faulted = true;
            if (primary != secondary) primary.addSuppressed(secondary);
        }
    }

    /**
     * Cierra la autoridad y el Virtual Disk bajo exclusión.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
    @Override public synchronized void close() throws IOException {
        disk.close();
        closed = true;
    }
}
