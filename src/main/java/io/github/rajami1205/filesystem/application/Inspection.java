package io.github.rajami1205.filesystem.application;

import io.github.rajami1205.filesystem.infrastructure.disk.IdentityCodec;
import io.github.rajami1205.filesystem.infrastructure.disk.IndexedLayout;
import io.github.rajami1205.filesystem.infrastructure.disk.IndexedLayout.Chain;
import io.github.rajami1205.filesystem.infrastructure.disk.StorageCodec;
import io.github.rajami1205.filesystem.model.disk.AllocationBitmap;
import io.github.rajami1205.filesystem.model.disk.DirectoryEntry;
import io.github.rajami1205.filesystem.model.disk.DiskGeometry;
import io.github.rajami1205.filesystem.model.disk.Fcb;
import io.github.rajami1205.filesystem.model.identity.Credential;
import io.github.rajami1205.filesystem.model.identity.Identity.Group;
import io.github.rajami1205.filesystem.model.identity.Identity.User;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import static io.github.rajami1205.filesystem.application.DirectoryHierarchy.Mode.NO_FOLLOW_FINAL_LINK;

/**
 * FS-F12 read-only views built from the real persistent structures. The caller holds the storage
 * exclusion and has already authorized the actor; nothing here writes to the disk.
 */
final class Inspection {
    /** One connection as the Runtime sees it; uid and cwd are -1 before login. */
    record SessionInfo(UUID id, String state, int uid, int cwd, int handles) {}

    record OpenHandle(int fcb, boolean write) {}

    /** Volatile Runtime state captured under the Runtime lock, never the discovery secret. */
    record Activity(String lifecycle, UUID instance, long pid, int port, List<SessionInfo> sessions,
                    List<OpenHandle> handles) {}

    static final int MBR = 1, SUPERBLOCK = 2, BITMAP = 3, BLOCK = 4, FCB = 5, FILE = 6, DIRECTORIES = 7,
            USERS = 8, GROUPS = 9, SESSIONS = 10, RUNTIME = 11, INTEGRITY = 12;
    static final int MAX_BITMAP_BLOCKS = 16384;
    /** Long lists of block IDs or names are cut here so tables stay readable. */
    private static final int MAX_LIST_TEXT = 200;
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private final IndexedStorage storage;
    private final DiskGeometry geometry;
    private final DirectoryHierarchy tree;
    private final IdentityCatalog identities;
    private final Activity activity;

    Inspection(IndexedStorage storage, DirectoryHierarchy tree, IdentityCatalog identities, Activity activity) {
        this.storage = storage;
        this.geometry = storage.geometry();
        this.tree = tree;
        this.identities = identities;
        this.activity = activity;
    }

    // ---- infoFS --------------------------------------------------------------------------

    Report info() throws IOException {
        IndexedLayout.DiskUsage usage = storage.inspect();
        AllocationBitmap bitmap = storage.bitmap();
        long logicalBytes = 0;
        long dataBlocks = 0;
        long indexBlocks = 0;
        int activeFcbs = 0;
        for (Fcb fcb : tree.records) {
            if (fcb == null) {
                continue;
            }
            Chain chain = storage.chain(fcb, bitmap);
            logicalBytes += fcb.size();
            dataBlocks += chain.data().size();
            indexBlocks += chain.indices().size();
            activeFcbs++;
        }
        int blockSize = geometry.blockSize();
        int totalBlocks = geometry.totalBlocks();
        int usedBlocks = totalBlocks - usage.free();
        var sections = new ArrayList<Report.Section>();

        var volume = new ArrayList<List<String>>();
        volume.add(List.of("Nombre", storage.volume()));
        volume.add(List.of("UUID", storage.owner().uuid().toString()));
        volume.add(List.of("Capacidad", bytesText(geometry.diskBytes())));
        volume.add(List.of("Tamaño de bloque", blockSize + " B"));
        volume.add(List.of("Bloques totales", String.valueOf(totalBlocks)));
        volume.add(List.of("Asignación", "INDEXED (índices encadenados)"));
        volume.add(List.of("Creado", time(storage.created())));
        sections.add(Report.table("Volumen", List.of("Campo", "Valor"), volume));

        var space = new ArrayList<List<String>>();
        space.add(spaceRow("Reservados (MBR, superbloque, bitmap, tablas)", usage.reserved()));
        space.add(spaceRow("Índices", usage.indices()));
        space.add(spaceRow("Datos de directorios", usage.directories()));
        space.add(spaceRow("Datos de archivos", usage.files()));
        space.add(spaceRow("Datos de links", usage.links()));
        space.add(spaceRow("Usados (total)", usedBlocks));
        space.add(spaceRow("Libres", usage.free()));
        sections.add(Report.table("Espacio", List.of("Categoría", "Bloques", "Bytes", "%"), space));

        var bar = ByteBuffer.allocate(24);
        bar.putInt(usage.reserved());
        bar.putInt(usage.indices());
        bar.putInt(usage.directories());
        bar.putInt(usage.files());
        bar.putInt(usage.links());
        bar.putInt(usage.free());
        sections.add(Report.data("Uso del disco", Report.Kind.BAR, 0, bar.array()));

        long dataBytes = dataBlocks * blockSize;
        long indexBytes = indexBlocks * blockSize;
        long allocatedBytes = dataBytes + indexBytes;
        long fragmentation = dataBytes - logicalBytes;
        String efficiency = "n/d (sin contenido)";
        if (allocatedBytes > 0) {
            efficiency = percent(logicalBytes, allocatedBytes);
        }
        var content = new ArrayList<List<String>>();
        content.add(List.of("Tamaño lógico total", bytesText(logicalBytes)));
        content.add(List.of("Asignado (datos + índices)", bytesText(allocatedBytes)));
        content.add(List.of("Overhead de índices", bytesText(indexBytes)));
        content.add(List.of("Fragmentación interna", bytesText(fragmentation)));
        content.add(List.of("Eficiencia (lógico / asignado)", efficiency));
        sections.add(Report.table("Contenido", List.of("Campo", "Valor"), content));

        var tables = new ArrayList<List<String>>();
        tables.add(List.of("FCB", activeFcbs + " de " + geometry.fcbCapacity()));
        tables.add(List.of("Usuarios", count(identities.users) + " de " + DiskGeometry.USER_COUNT));
        tables.add(List.of("Grupos", count(identities.groups) + " de " + DiskGeometry.GROUP_COUNT));
        sections.add(Report.table("Tablas", List.of("Tabla", "Registros activos"), tables));

        var runtime = new ArrayList<List<String>>();
        runtime.add(List.of("Conexiones", String.valueOf(activity.sessions().size())));
        runtime.add(List.of("Sesiones autenticadas", String.valueOf(authenticatedSessions())));
        runtime.add(List.of("Archivos abiertos", String.valueOf(distinctOpenFiles())));
        runtime.add(List.of("Handles", String.valueOf(activity.handles().size())));
        sections.add(Report.table("Runtime", List.of("Campo", "Valor"), runtime));
        return new Report(sections, false);
    }

    private List<String> spaceRow(String category, long blocks) {
        long bytes = blocks * geometry.blockSize();
        String share = percent(blocks, geometry.totalBlocks());
        return List.of(category, String.valueOf(blocks), String.valueOf(bytes), share);
    }

    // ---- viewFCB -------------------------------------------------------------------------

    /** A link shows its own FCB, authorized through its parent; anything else needs r on itself. */
    Report viewFcb(User user, int cwd, String path) throws IOException {
        Fcb fcb = tree.resolveAuthorized(cwd, path, NO_FOLLOW_FINAL_LINK, user).resource();
        if (fcb.type() == Fcb.Type.SYMBOLIC_LINK) {
            Fcb parent = tree.active(fcb.parent());
            user.require(parent, 4);
        } else {
            user.require(fcb, 4);
        }
        return new Report(fcbSections(fcb), false);
    }

    private List<Report.Section> fcbSections(Fcb fcb) throws IOException {
        Chain chain = storage.chain(fcb, storage.bitmap());
        var sections = new ArrayList<Report.Section>();

        var identity = new ArrayList<List<String>>();
        identity.add(List.of("ID", String.valueOf(fcb.id())));
        identity.add(List.of("Ruta", tree.path(fcb.id())));
        identity.add(List.of("Tipo", typeName(fcb.type())));
        identity.add(List.of("Permisos", Fcb.modeText(fcb.mode())));
        identity.add(List.of("Dueño", userName(fcb.owner()) + " (UID " + fcb.owner() + ")"));
        identity.add(List.of("Grupo", groupName(fcb.group()) + " (GID " + fcb.group() + ")"));
        identity.add(List.of("Creado", time(fcb.created())));
        identity.add(List.of("Modificado", time(fcb.modified())));
        identity.add(List.of("Último acceso", "no se registra (noatime, -1)"));
        identity.add(List.of("FCB padre", String.valueOf(fcb.parent())));
        identity.add(List.of("Primer índice", String.valueOf(fcb.firstIndex())));
        identity.add(List.of("Abierto", openStatus(fcb.id())));
        if (fcb.type() == Fcb.Type.SYMBOLIC_LINK) {
            identity.add(List.of("Destino", tree.linkTarget(fcb.id())));
        }
        sections.add(Report.table("FCB " + fcb.id(), List.of("Campo", "Valor"), identity));

        long dataBytes = (long) chain.data().size() * geometry.blockSize();
        long indexBytes = (long) chain.indices().size() * geometry.blockSize();
        var space = new ArrayList<List<String>>();
        space.add(List.of("Tamaño lógico", bytesText(fcb.size())));
        space.add(List.of("Bloques de datos", String.valueOf(chain.data().size())));
        space.add(List.of("Bloques de índice", String.valueOf(chain.indices().size())));
        space.add(List.of("Asignado", bytesText(dataBytes + indexBytes)));
        space.add(List.of("Fragmentación interna", bytesText(dataBytes - fcb.size())));
        space.add(List.of("Overhead de índices", bytesText(indexBytes)));
        sections.add(Report.table("Espacio", List.of("Campo", "Valor"), space));

        sections.add(indexChain(chain));
        return sections;
    }

    /** One row per data block, read from the persisted index blocks themselves. */
    private Report.Section indexChain(Chain chain) throws IOException {
        var rows = new ArrayList<List<String>>();
        for (int i = 0; i < chain.indices().size(); i++) {
            int indexBlock = chain.indices().get(i);
            var index = StorageCodec.readIndex(storage.block(indexBlock), geometry);
            List<Integer> references = index.references();
            for (int position = 0; position < references.size(); position++) {
                String indexText = "";
                String nextText = "";
                if (position == 0) {
                    indexText = String.valueOf(indexBlock);
                    nextText = String.valueOf(index.next());
                }
                rows.add(List.of(indexText, nextText, String.valueOf(position),
                        String.valueOf(references.get(position))));
            }
        }
        String title = "Cadena de índices (vacía: sin bloques asignados)";
        if (!rows.isEmpty()) {
            title = "Cadena de índices";
        }
        return Report.table(title, List.of("Índice", "Siguiente", "Posición", "Bloque de datos"), rows);
    }

    private String openStatus(int fcbId) {
        int readers = 0;
        boolean writer = false;
        for (OpenHandle handle : activity.handles()) {
            if (handle.fcb() != fcbId) {
                continue;
            }
            if (handle.write()) {
                writer = true;
            } else {
                readers++;
            }
        }
        if (writer) {
            return "sí, en escritura (note)";
        }
        if (readers > 0) {
            return "sí, " + readers + " lectura(s)";
        }
        return "no";
    }

    // ---- inspectFS (root only; the caller checked it) ------------------------------------

    Report inspect(User root, int cwd, int view, int start, int count, String path) throws IOException {
        return switch (view) {
            case MBR -> mbr();
            case SUPERBLOCK -> superblock();
            case BITMAP -> bitmap(start, count);
            case BLOCK -> block(start);
            case FCB -> fcbTable();
            case FILE -> file(root, cwd, path);
            case DIRECTORIES -> directories(root, cwd, path);
            case USERS -> users();
            case GROUPS -> groups();
            case SESSIONS -> sessions();
            case RUNTIME -> runtime();
            case INTEGRITY -> integrity();
            default -> throw new IllegalArgumentException("Unknown inspectFS view");
        };
    }

    /** Fields come from the validated header and geometry: validation proves the bytes hold them. */
    private Report mbr() throws IOException {
        storage.formatted();
        var rows = new ArrayList<List<String>>();
        rows.add(List.of("0–7", "Firma", "OSFSIMG1"));
        rows.add(List.of("8–11", "Versión", "1"));
        rows.add(List.of("12–27", "UUID del disco", storage.owner().uuid().toString()));
        rows.add(List.of("28–445", "Reservado", "ceros (sin código de arranque)"));
        rows.add(List.of("446", "Partición 0: arranque", "0x80 (activa)"));
        rows.add(List.of("450", "Partición 0: tipo", "0xDA (educativo)"));
        rows.add(List.of("454–457", "Partición 0: LBA inicial", String.valueOf(geometry.startLba())));
        rows.add(List.of("458–461", "Partición 0: sectores", String.valueOf(geometry.partitionSectors())));
        rows.add(List.of("462–509", "Particiones 1–3", "vacías (ceros)"));
        rows.add(List.of("510–511", "Firma de arranque", "55 AA"));
        byte[] sector = Arrays.copyOf(storage.block(0), DiskGeometry.SECTOR_BYTES);
        var sections = new ArrayList<Report.Section>();
        sections.add(Report.table("MBR (bloque 0)", List.of("Offset", "Campo", "Valor"), rows));
        sections.add(Report.data("Bytes 0–511", Report.Kind.HEX, 0, sector));
        return new Report(sections, false);
    }

    private Report superblock() throws IOException {
        boolean formatted = storage.formatted();
        String status = "0 INCOMPLETE";
        if (formatted) {
            status = "1 FORMATTED";
        }
        var rows = new ArrayList<List<String>>();
        rows.add(List.of("0", "Firma", "OSFSVOL1"));
        rows.add(List.of("8", "Versión", "1"));
        rows.add(List.of("12", "Tamaño de cabecera", "256 B"));
        rows.add(List.of("16", "Tamaño de bloque", geometry.blockSize() + " B"));
        rows.add(List.of("20", "Asignación", "1 INDEXED"));
        rows.add(List.of("24", "Bytes del disco", String.valueOf(geometry.diskBytes())));
        rows.add(List.of("32", "LBA inicial", String.valueOf(geometry.startLba())));
        rows.add(List.of("36", "Sectores de la partición", String.valueOf(geometry.partitionSectors())));
        rows.add(List.of("40", "Bloques totales", String.valueOf(geometry.totalBlocks())));
        rows.add(List.of("44", "Primer bloque asignable", String.valueOf(geometry.firstAllocatable())));
        rows.add(List.of("48", "Bitmap", region(DiskGeometry.BITMAP_START, geometry.bitmapBlocks())));
        rows.add(List.of("56", "Tabla de usuarios", table(geometry.userStart(), geometry.userBlocks(),
                DiskGeometry.USER_BYTES, DiskGeometry.USER_COUNT)));
        rows.add(List.of("72", "Tabla de grupos", table(geometry.groupStart(), geometry.groupBlocks(),
                DiskGeometry.GROUP_BYTES, DiskGeometry.GROUP_COUNT)));
        rows.add(List.of("88", "Tabla de FCB", table(geometry.fcbStart(), geometry.fcbBlocks(),
                DiskGeometry.FCB_BYTES, geometry.fcbCapacity())));
        rows.add(List.of("104", "FCB raíz", "0"));
        rows.add(List.of("108", "UID raíz", "0"));
        rows.add(List.of("112", "UUID", storage.owner().uuid().toString()));
        rows.add(List.of("128–193", "Nombre del volumen", storage.volume()));
        rows.add(List.of("200", "Creación", time(storage.created())));
        rows.add(List.of("208", "Estado", status));
        byte[] header = Arrays.copyOf(storage.block(1), 256);
        long headerOffset = geometry.offset(1);
        var sections = new ArrayList<Report.Section>();
        sections.add(Report.table("Superbloque (bloque 1)", List.of("Offset", "Campo", "Valor"), rows));
        sections.add(Report.data("Cabecera, bytes 0–255 del bloque 1", Report.Kind.HEX, headerOffset, header));
        return new Report(sections, false);
    }

    private static String region(int start, int blocks) {
        return "bloques " + start + "–" + (start + blocks - 1) + " (" + blocks + ")";
    }

    private static String table(int start, int blocks, int recordBytes, int capacity) {
        return region(start, blocks) + ", " + capacity + " registros de " + recordBytes + " B";
    }

    private Report bitmap(int start, int count) throws IOException {
        int totalBlocks = geometry.totalBlocks();
        if (start < 0 || start >= totalBlocks || count < 1 || count > MAX_BITMAP_BLOCKS) {
            throw new IllegalArgumentException("Invalid bitmap range");
        }
        int end = (int) Math.min(totalBlocks, (long) start + count);
        BlockMap map = blockMap();
        byte[] letters = Arrays.copyOfRange(map.letters(), start, end);
        var rows = new ArrayList<List<String>>();
        String legend = "MIDFL.?";
        for (int i = 0; i < legend.length(); i++) {
            char letter = legend.charAt(i);
            int blocks = 0;
            for (byte value : letters) {
                if (value == letter) {
                    blocks++;
                }
            }
            if (blocks > 0 || letter != '?') {
                rows.add(List.of(String.valueOf(letter), letterMeaning(letter), String.valueOf(blocks)));
            }
        }
        var sections = new ArrayList<Report.Section>();
        String title = "Bitmap, bloques " + start + "–" + (end - 1) + " de " + totalBlocks;
        sections.add(Report.data(title, Report.Kind.MAP, start, letters));
        sections.add(Report.table("Leyenda", List.of("Letra", "Significado", "Bloques en el rango"), rows));
        return new Report(sections, false);
    }

    private Report block(int id) throws IOException {
        if (id < 0 || id >= geometry.totalBlocks()) {
            throw new IllegalArgumentException("Invalid block ID");
        }
        BlockMap map = blockMap();
        char letter = (char) map.letters()[id];
        boolean occupied = storage.bitmap().occupied(id);
        var rows = new ArrayList<List<String>>();
        rows.add(List.of("Bloque", String.valueOf(id)));
        rows.add(List.of("Offset en el disco", String.valueOf(geometry.offset(id))));
        rows.add(List.of("Región", regionName(id)));
        rows.add(List.of("Rol", letter + " " + letterMeaning(letter)));
        rows.add(List.of("Bit del bitmap", occupied ? "1 ocupado" : "0 libre"));
        int owner = map.owners()[id];
        if (owner >= 0) {
            rows.add(List.of("FCB dueño", owner + " (" + tree.path(owner) + ")"));
        }
        var sections = new ArrayList<Report.Section>();
        if (letter == '.') {
            rows.add(List.of("Contenido", "libre: no se muestra contenido residual"));
            sections.add(Report.table("Bloque " + id, List.of("Campo", "Valor"), rows));
            return new Report(sections, false);
        }
        byte[] content = storage.block(id);
        boolean userTable = id >= geometry.userStart() && id < geometry.groupStart();
        if (userTable) {
            IdentityCodec.hideCredentials(geometry, content);
            rows.add(List.of("Credenciales", "sal y hash de cada usuario ocultos (en cero)"));
        }
        sections.add(Report.table("Bloque " + id, List.of("Campo", "Valor"), rows));
        sections.add(Report.data("Contenido", Report.Kind.HEX, geometry.offset(id), content));
        return new Report(sections, false);
    }

    private String regionName(int id) {
        if (id == 0) {
            return "MBR";
        }
        if (id == 1) {
            return "Superbloque";
        }
        if (id < geometry.userStart()) {
            return "Bitmap";
        }
        if (id < geometry.groupStart()) {
            return "Tabla de usuarios";
        }
        if (id < geometry.fcbStart()) {
            return "Tabla de grupos";
        }
        if (id < geometry.firstAllocatable()) {
            return "Tabla de FCB";
        }
        return "Área dinámica";
    }

    private Report fcbTable() {
        var rows = new ArrayList<List<String>>();
        for (Fcb fcb : tree.records) {
            if (fcb == null) {
                continue;
            }
            rows.add(List.of(String.valueOf(fcb.id()), typeName(fcb.type()), Fcb.modeText(fcb.mode()),
                    userName(fcb.owner()), groupName(fcb.group()), String.valueOf(fcb.parent()),
                    String.valueOf(fcb.firstIndex()), String.valueOf(fcb.size()), time(fcb.modified())));
        }
        var columns = List.of("ID", "Tipo", "Permisos", "Dueño", "Grupo", "Padre", "Primer índice", "Tamaño",
                "Modificado");
        String title = "Tabla de FCB: " + rows.size() + " activos de " + geometry.fcbCapacity();
        return new Report(List.of(Report.table(title, columns, rows)), false);
    }

    /** Directory entry → FCB → index blocks → data blocks → bitmap bits, without following a final link. */
    private Report file(User root, int cwd, String path) throws IOException {
        Fcb fcb = tree.resolveAuthorized(cwd, path, NO_FOLLOW_FINAL_LINK, root).resource();
        var entry = new ArrayList<List<String>>();
        if (fcb.id() == 0) {
            entry.add(List.of("Entrada", "la raíz no tiene entrada de directorio"));
        } else {
            String fullPath = tree.path(fcb.id());
            String name = fullPath.substring(fullPath.lastIndexOf('/') + 1);
            entry.add(List.of("Directorio padre", tree.path(fcb.parent()) + " (FCB " + fcb.parent() + ")"));
            entry.add(List.of("Nombre en la entrada", name));
            entry.add(List.of("FCB de la entrada", String.valueOf(fcb.id())));
        }
        var sections = new ArrayList<Report.Section>();
        sections.add(Report.table("Entrada de directorio", List.of("Campo", "Valor"), entry));
        sections.addAll(fcbSections(fcb));

        AllocationBitmap bitmap = storage.bitmap();
        Chain chain = storage.chain(fcb, bitmap);
        var bits = new ArrayList<List<String>>();
        for (int indexBlock : chain.indices()) {
            bits.add(bitRow(bitmap, indexBlock, "índice"));
        }
        for (int dataBlock : chain.data()) {
            bits.add(bitRow(bitmap, dataBlock, "datos"));
        }
        sections.add(Report.table("Bitmap", List.of("Bloque", "Rol", "Byte del bitmap", "Bit"), bits));
        return new Report(sections, false);
    }

    private static List<String> bitRow(AllocationBitmap bitmap, int block, String role) {
        String byteIndex = String.valueOf(block / 8);
        String bit = (block % 8) + " = " + (bitmap.occupied(block) ? "1 ocupado" : "0 libre");
        return List.of(String.valueOf(block), role, byteIndex, bit);
    }

    /** Preorder walk of the directories below path, in the physical order of their entries. */
    private Report directories(User root, int cwd, String path) throws IOException {
        Fcb start = tree.resolveAuthorized(cwd, path, NO_FOLLOW_FINAL_LINK, root).resource();
        if (start.type() != Fcb.Type.DIRECTORY) {
            throw new DirectoryHierarchy.InvalidType();
        }
        AllocationBitmap bitmap = storage.bitmap();
        var directoryRows = new ArrayList<List<String>>();
        var entryRows = new ArrayList<List<String>>();
        var pending = new ArrayDeque<Fcb>();
        pending.push(start);
        while (!pending.isEmpty()) {
            Fcb directory = pending.pop();
            List<DirectoryEntry> entries = tree.entries(directory.id());
            Chain chain = storage.chain(directory, bitmap);
            directoryRows.add(List.of(tree.path(directory.id()), String.valueOf(directory.id()),
                    String.valueOf(entries.size()), String.valueOf(directory.size()),
                    joined(toText(chain.indices())), joined(toText(chain.data()))));
            var children = new ArrayList<Fcb>();
            for (DirectoryEntry entry : entries) {
                Fcb child = tree.active(entry.child());
                entryRows.add(List.of(String.valueOf(directory.id()), entry.name(), String.valueOf(child.id()),
                        typeName(child.type())));
                if (child.type() == Fcb.Type.DIRECTORY) {
                    children.add(child);
                }
            }
            // The stack pops the first child directory first.
            for (Fcb child : children.reversed()) {
                pending.push(child);
            }
        }
        var sections = new ArrayList<Report.Section>();
        sections.add(Report.table("Directorios", List.of("Ruta", "FCB", "Entradas", "Bytes", "Índices",
                "Bloques de datos"), directoryRows));
        sections.add(Report.table("Entradas", List.of("FCB directorio", "Nombre", "FCB hijo", "Tipo"), entryRows));
        return new Report(sections, false);
    }

    private Report users() {
        var rows = new ArrayList<List<String>>();
        for (User user : identities.users) {
            if (user == null) {
                continue;
            }
            String groups = groupName(user.gid());
            boolean implicitUsers = user.uid() != 0 && user.gid() != 1;
            if (implicitUsers) {
                groups = groups + ", users";
            }
            rows.add(List.of(String.valueOf(user.uid()), user.name(), user.fullName(), groupName(user.gid()), groups,
                    tree.path(user.home()), time(user.created())));
        }
        var credentials = new ArrayList<List<String>>();
        credentials.add(List.of("Algoritmo", "PBKDF2-HMAC-SHA256 (ID " + Credential.ALGORITHM + ")"));
        credentials.add(List.of("Iteraciones", String.valueOf(Credential.ITERATIONS)));
        credentials.add(List.of("Sal y hash", "ocultos"));
        var sections = new ArrayList<Report.Section>();
        sections.add(Report.table("Usuarios", List.of("UID", "Usuario", "Nombre completo", "Grupo primario",
                "Grupos", "HOME", "Creado"), rows));
        sections.add(Report.table("Credenciales", List.of("Campo", "Valor"), credentials));
        return new Report(sections, false);
    }

    /** Members are derived: the users whose primary group it is, and every ordinary user for users. */
    private Report groups() {
        var rows = new ArrayList<List<String>>();
        for (Group group : identities.groups) {
            if (group == null) {
                continue;
            }
            var members = new ArrayList<String>();
            for (User user : identities.users) {
                if (user == null) {
                    continue;
                }
                boolean primary = user.gid() == group.gid();
                boolean implicitUsers = group.gid() == 1 && user.uid() != 0;
                if (primary || implicitUsers) {
                    members.add(user.name());
                }
            }
            rows.add(List.of(String.valueOf(group.gid()), group.name(), time(group.created()), joined(members)));
        }
        return new Report(List.of(Report.table("Grupos", List.of("GID", "Grupo", "Creado", "Miembros"), rows)), false);
    }

    private Report sessions() {
        var rows = new ArrayList<List<String>>();
        for (SessionInfo session : activity.sessions()) {
            String user = "(sin autenticar)";
            if (session.uid() >= 0) {
                user = userName(session.uid());
            }
            String cwd = "-";
            if (session.cwd() >= 0) {
                cwd = tree.path(session.cwd());
            }
            String shortId = session.id().toString().substring(0, 8);
            rows.add(List.of(shortId, session.state(), user, cwd, String.valueOf(session.handles())));
        }
        var columns = List.of("Sesión", "Estado", "Usuario", "Directorio actual", "Handles");
        return new Report(List.of(Report.table("Sesiones", columns, rows)), false);
    }

    private Report runtime() throws IOException {
        var rows = new ArrayList<List<String>>();
        rows.add(List.of("Estado", activity.lifecycle()));
        rows.add(List.of("Instancia", activity.instance().toString()));
        rows.add(List.of("PID", String.valueOf(activity.pid())));
        rows.add(List.of("Endpoint", "127.0.0.1:" + activity.port()));
        rows.add(List.of("Disco", storage.owner().path().toString()));
        rows.add(List.of("UUID del disco", storage.owner().uuid().toString()));
        rows.add(List.of("Conexiones admitidas", activity.sessions().size() + " de 32"));
        rows.add(List.of("Sesiones autenticadas", String.valueOf(authenticatedSessions())));
        rows.add(List.of("Archivos abiertos", String.valueOf(distinctOpenFiles())));
        rows.add(List.of("Handles", String.valueOf(activity.handles().size())));
        rows.add(List.of("Secreto de discovery", "no se muestra"));
        return new Report(List.of(Report.table("Runtime", List.of("Campo", "Valor"), rows)), false);
    }

    @FunctionalInterface
    private interface Check { void run() throws IOException; }

    /** Runs the real validations again; a failure is reported with its message, never as OK. */
    private Report integrity() {
        var rows = new ArrayList<List<String>>();
        rows.add(check("D01 estructura: MBR, superbloque y bitmap", () -> {
            if (!storage.formatted()) {
                throw new IllegalStateException("el disco no está FORMATTED");
            }
            storage.bitmap();
        }));
        rows.add(check("D02 bloques: cadenas, dueños únicos, sin huérfanos", storage::inspect));
        rows.add(check("D03 jerarquía: entradas, padres, rutas, sin ciclos", storage::inspectHierarchy));
        rows.add(check("Identidades: usuarios, grupos, HOME y dueños", () -> {
            OperationalFileSystem.validateIdentities(storage);
        }));
        return new Report(List.of(Report.table("Integridad", List.of("Verificación", "Resultado"), rows)), false);
    }

    private static List<String> check(String name, Check check) {
        try {
            check.run();
            return List.of(name, "OK");
        } catch (IOException | RuntimeException failure) {
            return List.of(name, "FALLO: " + failure.getMessage());
        }
    }

    // ---- Block roles ---------------------------------------------------------------------

    /** The letter of every block and the FCB owning each dynamic block, from the real chains. */
    private record BlockMap(byte[] letters, int[] owners) {}

    private BlockMap blockMap() throws IOException {
        AllocationBitmap bitmap = storage.bitmap();
        int totalBlocks = geometry.totalBlocks();
        byte[] letters = new byte[totalBlocks];
        int[] owners = new int[totalBlocks];
        Arrays.fill(owners, -1);
        for (int id = 0; id < totalBlocks; id++) {
            if (id < geometry.firstAllocatable()) {
                letters[id] = 'M';
            } else if (bitmap.occupied(id)) {
                // Allocated but not reached by any chain; mount rejects this, so it only shows corruption.
                letters[id] = '?';
            } else {
                letters[id] = '.';
            }
        }
        for (Fcb fcb : tree.records) {
            if (fcb == null) {
                continue;
            }
            Chain chain = storage.chain(fcb, bitmap);
            for (int indexBlock : chain.indices()) {
                letters[indexBlock] = 'I';
                owners[indexBlock] = fcb.id();
            }
            byte dataLetter = dataLetter(fcb.type());
            for (int dataBlock : chain.data()) {
                letters[dataBlock] = dataLetter;
                owners[dataBlock] = fcb.id();
            }
        }
        return new BlockMap(letters, owners);
    }

    private static byte dataLetter(Fcb.Type type) {
        return switch (type) {
            case DIRECTORY -> 'D';
            case FILE -> 'F';
            case SYMBOLIC_LINK -> 'L';
        };
    }

    private static String letterMeaning(char letter) {
        return switch (letter) {
            case 'M' -> "metadatos reservados";
            case 'I' -> "bloque de índice";
            case 'D' -> "datos de directorio";
            case 'F' -> "datos de archivo";
            case 'L' -> "datos de link";
            case '.' -> "libre";
            default -> "ocupado sin dueño (inconsistente)";
        };
    }

    // ---- Small helpers -------------------------------------------------------------------

    private int authenticatedSessions() {
        int authenticated = 0;
        for (SessionInfo session : activity.sessions()) {
            if (session.uid() >= 0) {
                authenticated++;
            }
        }
        return authenticated;
    }

    private int distinctOpenFiles() {
        var files = new java.util.HashSet<Integer>();
        for (OpenHandle handle : activity.handles()) {
            files.add(handle.fcb());
        }
        return files.size();
    }

    private String userName(int uid) {
        return identities.users[uid].name();
    }

    private String groupName(int gid) {
        return identities.groups[gid].name();
    }

    private static int count(Object[] slots) {
        int active = 0;
        for (Object slot : slots) {
            if (slot != null) {
                active++;
            }
        }
        return active;
    }

    private static String typeName(Fcb.Type type) {
        return switch (type) {
            case FILE -> "archivo";
            case DIRECTORY -> "directorio";
            case SYMBOLIC_LINK -> "link";
        };
    }

    private static List<String> toText(List<Integer> ids) {
        var texts = new ArrayList<String>();
        for (int id : ids) {
            texts.add(String.valueOf(id));
        }
        return texts;
    }

    /** Comma-separated, cut after MAX_LIST_TEXT characters with the total count. */
    private static String joined(List<String> items) {
        if (items.isEmpty()) {
            return "-";
        }
        var text = new StringBuilder();
        for (String item : items) {
            String separator = text.isEmpty() ? "" : ", ";
            if (text.length() + separator.length() + item.length() > MAX_LIST_TEXT) {
                return text + " … (" + items.size() + " en total)";
            }
            text.append(separator).append(item);
        }
        return text.toString();
    }

    private static String time(long epochMillis) {
        return TIME.format(Instant.ofEpochMilli(epochMillis));
    }

    private static String percent(long part, long whole) {
        double share = 100.0 * part / whole;
        return String.format("%.1f %%", share);
    }

    private static String bytesText(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        double kib = bytes / 1024.0;
        if (kib < 1024) {
            return String.format("%d B (%.1f KiB)", bytes, kib);
        }
        double mib = kib / 1024.0;
        return String.format("%d B (%.1f MiB)", bytes, mib);
    }
}
