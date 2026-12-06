package io.github.rajami1205.filesystem.application;

import io.github.rajami1205.filesystem.model.disk.DiskGeometry;
import io.github.rajami1205.filesystem.model.disk.Fcb;
import io.github.rajami1205.filesystem.model.identity.Identity.User;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import static io.github.rajami1205.filesystem.application.DirectoryHierarchy.Mode.NO_FOLLOW_FINAL_LINK;

/**
 * infoFS and viewFCB, built from the real persistent structures. The caller holds the storage
 * exclusion and has already authenticated the actor; nothing here writes to the disk.
 */
final class FileSystemViews {
    /** One open handle as the Runtime sees it, for the open status of a FCB. */
    record OpenHandle(int fcb, boolean write) {}

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private final IndexedStorage storage;
    private final DirectoryHierarchy tree;
    private final IdentityCatalog identities;
    private final List<OpenHandle> handles;

    FileSystemViews(IndexedStorage storage, DirectoryHierarchy tree, IdentityCatalog identities,
                    List<OpenHandle> handles) {
        this.storage = storage;
        this.tree = tree;
        this.identities = identities;
        this.handles = handles;
    }

    /** Used space counts the reserved metadata too, so used plus available is the disk size. */
    Report info() throws IOException {
        DiskGeometry geometry = storage.geometry();
        long blockSize = geometry.blockSize();
        long freeBlocks = storage.inspect().free();
        long availableBytes = freeBlocks * blockSize;
        long usedBytes = geometry.diskBytes() - availableBytes;
        var fields = new ArrayList<Report.Field>();
        fields.add(new Report.Field("Nombre del FileSystem", storage.volume()));
        fields.add(new Report.Field("Tamaño", bytesText(geometry.diskBytes())));
        fields.add(new Report.Field("Espacio utilizado", bytesText(usedBytes)));
        fields.add(new Report.Field("Disponible", bytesText(availableBytes)));
        return new Report("Sistema de archivos", fields);
    }

    /** A link shows its own FCB, authorized through its parent; anything else needs r on itself. */
    Report viewFcb(User user, int cwd, String path) {
        Fcb fcb = tree.resolveAuthorized(cwd, path, NO_FOLLOW_FINAL_LINK, user).resource();
        if (fcb.type() == Fcb.Type.SYMBOLIC_LINK) {
            Fcb parent = tree.active(fcb.parent());
            user.require(parent, 4);
        } else {
            user.require(fcb, 4);
        }
        String location = tree.path(fcb.id());
        var fields = new ArrayList<Report.Field>();
        fields.add(new Report.Field("ID", String.valueOf(fcb.id())));
        fields.add(new Report.Field("Nombre", name(location)));
        fields.add(new Report.Field("Ruta", location));
        fields.add(new Report.Field("Tipo", typeName(fcb.type())));
        fields.add(new Report.Field("Permisos", Fcb.modeText(fcb.mode())));
        fields.add(new Report.Field("Dueño", identities.users[fcb.owner()].name() + " (UID " + fcb.owner() + ")"));
        fields.add(new Report.Field("Grupo", identities.groups[fcb.group()].name() + " (GID " + fcb.group() + ")"));
        fields.add(new Report.Field("Creado", time(fcb.created())));
        fields.add(new Report.Field("Modificado", time(fcb.modified())));
        fields.add(new Report.Field("Tamaño", bytesText(fcb.size())));
        fields.add(new Report.Field("Primer índice", String.valueOf(fcb.firstIndex())));
        fields.add(new Report.Field("Abierto", openStatus(fcb.id())));
        if (fcb.type() == Fcb.Type.SYMBOLIC_LINK) {
            fields.add(new Report.Field("Destino", tree.linkTarget(fcb.id())));
        }
        return new Report("FCB " + fcb.id(), fields);
    }

    private String openStatus(int fcbId) {
        int readers = 0;
        boolean writer = false;
        for (OpenHandle handle : handles) {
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

    private static String name(String path) {
        if (path.equals("/")) {
            return "/";
        }
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static String typeName(Fcb.Type type) {
        return switch (type) {
            case FILE -> "archivo";
            case DIRECTORY -> "directorio";
            case SYMBOLIC_LINK -> "link";
        };
    }

    private static String time(long epochMillis) {
        return TIME.format(Instant.ofEpochMilli(epochMillis));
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
