/*
 * Deriva los informes de inspección de las estructuras persistentes y los handles del Runtime. La
 * autorización limita los campos visibles.
 */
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
import java.util.Arrays;
import java.util.HexFormat;
import io.github.rajami1205.filesystem.model.disk.AllocationBitmap;
import static io.github.rajami1205.filesystem.application.DirectoryHierarchy.Mode.NO_FOLLOW_FINAL_LINK;

/**
 * Informes derivados de las estructuras persistentes bajo la exclusión del almacenamiento y con
 * Actor autenticado.
 */
final class FileSystemViews {
    /** Handle visible para el Runtime utilizado al determinar el estado de apertura del FCB. */
    record OpenHandle(int fcb, boolean write) {}

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private final IndexedStorage storage;
    private final DirectoryHierarchy tree;
    private final IdentityCatalog identities;
    private final List<OpenHandle> handles;

    /**
     * Reúne las vistas de almacenamiento e identidad para los informes.
     *
     * @param storage autoridad exclusiva de almacenamiento
     * @param tree vista de la jerarquía de directorios
     * @param identities catálogo de usuarios y grupos
     * @param handles handles visibles en la Open File Table
     */
    FileSystemViews(IndexedStorage storage, DirectoryHierarchy tree, IdentityCatalog identities,
                    List<OpenHandle> handles) {
        this.storage = storage;
        this.tree = tree;
        this.identities = identities;
        this.handles = handles;
    }

    /**
     * Reconcilia geometría, asignación y espacio libre para infoFS. El espacio usado incluye metadata
     * reservada, de modo que usado más disponible coincide con el tamaño del disco.
     *
     * @return informe con sus campos ordenados
     * @throws IOException si falla la operación de entrada o salida
     */
    Report info() throws IOException {
        DiskGeometry geometry = storage.geometry();
        long blockSize = geometry.blockSize();
        var usage = storage.inspect();
        long freeBlocks = usage.free();
        long availableBytes = freeBlocks * blockSize;
        long usedBytes = geometry.diskBytes() - availableBytes;
        var fields = new ArrayList<Report.Field>();
        fields.add(new Report.Field("Nombre del FileSystem", storage.volume()));
        fields.add(new Report.Field("Tamaño", bytesText(geometry.diskBytes())));
        fields.add(new Report.Field("Espacio utilizado", bytesText(usedBytes)));
        fields.add(new Report.Field("Disponible", bytesText(availableBytes)));
        add(fields,"Bytes por bloque",blockSize);
        add(fields,"Bloques totales",geometry.totalBlocks());
        add(fields,"Bloques usados",geometry.totalBlocks()-freeBlocks);
        add(fields,"Bloques libres",freeBlocks);
        add(fields,"Utilización",String.format("%.2f %%",100.0*usedBytes/geometry.diskBytes()));
        add(fields,"Reservados",usage.reserved());
        add(fields,"Índices",usage.indices());
        add(fields,"Datos directorios",usage.directories());
        add(fields,"Datos archivos",usage.files());
        add(fields,"Datos enlaces",usage.links());
        add(fields,"FCB activos",count(tree.records)+" / "+geometry.fcbCapacity());
        for (var type : Fcb.Type.values())
            add(fields,type.name(),Arrays.stream(tree.records).filter(f->f!=null && f.type()==type).count());
        add(fields,"Usuarios",count(identities.users)+" / "+identities.users.length);
        add(fields,"Grupos",count(identities.groups)+" / "+identities.groups.length);
        return new Report("Sistema de archivos", fields);
    }

    /**
     * Construye la vista autorizada de un FCB y su asignación. El link expone su propio FCB mediante
     * autorización del padre. Los demás recursos requieren Read sobre sí mismos.
     *
     * @param user usuario cuyos permisos se evalúan
     * @param cwd identificador del directorio de trabajo
     * @param path ruta virtual del recurso
     * @param page página solicitada
     * @return informe con sus campos ordenados
     * @throws IOException si falla la operación de entrada o salida
     */
    Report viewFcb(User user, int cwd, String path, int page) throws IOException {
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
        var usage=storage.usage(fcb.id());
        add(fields,"Bytes asignados",usage.allocatedBytes());
        add(fields,"Overhead de índices",usage.indexOverhead());
        add(fields,"Fragmentación interna",usage.internalFragmentation());
        add(fields,"Parent FCB",fcb.parent());
        add(fields,"Acceso (noatime)","-1");
        var bitmap=storage.bitmap();
        var chain=storage.chain(fcb,bitmap);
        // El recorrido ya contrastó cada referencia con el bitmap.
        int length=chain.indices().size()+chain.data().size();
        int end=Math.min(length,page+64);
        var indices=new ArrayList<Integer>();
        var data=new ArrayList<Integer>();
        for (int i=page;i<end;i++) {
            if (i<chain.indices().size()) indices.add(chain.indices().get(i));
            else data.add(chain.data().get(i-chain.indices().size()));
        }
        add(fields,"Índices ocupados",indices);
        add(fields,"Datos ocupados",data);
        if (end<length) Report.continuation(fields,end);
        return new Report("FCB " + fcb.id(), fields);
    }

    /**
     * Cuenta los slots ocupados de la tabla.
     *
     * @param slots registros de la tabla
     * @return cantidad de slots ocupados
     */
    private static long count(Object[] slots) { return Arrays.stream(slots).filter(java.util.Objects::nonNull).count(); }

    /**
     * Añade un campo al informe.
     *
     * @param fields campos ordenados del informe
     * @param key nombre del campo
     * @param value valor que se incorpora
     */
    private static void add(List<Report.Field> fields,String key,Object value) {
        fields.add(new Report.Field(key,String.valueOf(value)));
    }

    /**
     * Construye la página solicitada de inspección estructural.
     *
     * @param user usuario cuyos permisos se evalúan
     * @param cwd identificador del directorio de trabajo
     * @param args argumentos de la llamada
     * @param page página solicitada
     * @return informe con sus campos ordenados
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    Report inspection(User user,int cwd,List<String> args,int page) throws IOException {
        String command=args.getFirst();
        int n=args.size();
        var g=storage.geometry();
        var fields=new ArrayList<Report.Field>();
        switch (command) {
            case "file" -> {
                require(n==2);
                return viewFcb(user,cwd,args.get(1),page);
            }
            case "mbr","superblock","block" -> {
                require(n==(command.equals("block") ? 2 : 1));
                int id=command.equals("block") ? Integer.parseInt(args.get(1)) : command.equals("mbr") ? 0 : 1;
                var bytes=storage.inspectionBytes(id,storage.bitmap());
                add(fields,"Bloque",id);
                if (id<=1) {
                    add(fields,"Volumen",storage.volume()); // Valida ambos encabezados.
                    add(fields,"UUID",storage.owner().uuid());
                    add(fields,"Magic",new String(bytes,0,8,java.nio.charset.StandardCharsets.US_ASCII));
                    add(fields,"Versión",java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(8));
                    add(fields,"LBA inicial",g.startLba());
                    add(fields,"Sectores",g.partitionSectors());
                    if (id==0) {
                        add(fields,"Partición activa",String.format("0x%02X",bytes[446]));
                        add(fields,"Tipo de partición",String.format("0x%02X",bytes[450]));
                        add(fields,"Firma MBR",HexFormat.of().formatHex(bytes,510,512));
                    }
                    if (id==1) {
                        add(fields,"Bytes por bloque",g.blockSize());
                        add(fields,"Primer bloque dinámico",g.firstAllocatable());
                        add(fields,"Estado",storage.formatted() ? "FORMATTED" : "INCOMPLETE");
                        add(fields,"Capacidad (bytes)",g.diskBytes());
                        add(fields,"Bloques totales",g.totalBlocks());
                        add(fields,"Asignación","INDEXED");
                        add(fields,"Bitmap (inicio, bloques)",DiskGeometry.BITMAP_START+", "+g.bitmapBlocks());
                        add(fields,"Usuarios (inicio, bloques)",g.userStart()+", "+g.userBlocks());
                        add(fields,"Grupos (inicio, bloques)",g.groupStart()+", "+g.groupBlocks());
                        add(fields,"FCB (inicio, bloques)",g.fcbStart()+", "+g.fcbBlocks());
                    }
                }
                if (bytes.length==0) add(fields,"Contenido","omitido (libre o tabla de credenciales)");
                for (int i=0;i<bytes.length;i+=128)
                    add(fields,"+"+i,HexFormat.of().formatHex(bytes,i,Math.min(bytes.length,i+128)));
            }
            case "bitmap" -> {
                require(n<=3);
                int start=n>=2 ? Integer.parseInt(args.get(1)) : 0;
                int size=n==3 ? Integer.parseInt(args.get(2)) : 64;
                require(start>=0 && start<g.totalBlocks() && size>0 && size<=64);
                int end=Math.min(g.totalBlocks(),start+size);
                var bitmap=storage.bitmap();
                String[] roles=new String[end-start];
                for (int i=start;i<end;i++) roles[i-start]=i<g.firstAllocatable() ? "M" : bitmap.occupied(i) ? "?" : "libre";
                if (end>g.firstAllocatable()) for (var f : tree.records) {
                    if (f==null || f.firstIndex()<0) continue;
                    var chain=storage.chain(f,bitmap);
                    mark(roles,start,chain.indices(),"I");
                    mark(roles,start,chain.data(),switch(f.type()) {
                        case FILE -> "F"; case DIRECTORY -> "D"; case SYMBOLIC_LINK -> "L";
                    });
                }
                for (int i=start;i<end;i++) add(fields,""+i,roles[i-start]);
            }
            case "users","groups","fcb","directories" -> {
                require(n==1 || command.equals("directories") && n==2);
                String prefix="";
                if (command.equals("directories")) {
                    var dir=tree.resolveAuthorized(cwd,n==2 ? args.get(1) : "/",NO_FOLLOW_FINAL_LINK,user).resource();
                    require(dir.type()==Fcb.Type.DIRECTORY);
                    prefix=tree.path(dir.id());
                }
                int max=command.equals("users") ? identities.users.length : command.equals("groups") ? identities.groups.length : tree.records.length;
                for(int i=page;i<max;i++) {
                    String value;
                    if(command.equals("users")) {
                        var u=identities.users[i]; if(u==null) continue;
                        value=u.name()+" GID "+u.gid()+" HOME FCB "+u.home()+" "+u.fullName();
                    } else if(command.equals("groups")) {
                        var group=identities.groups[i]; if(group==null) continue;
                        value=group.name();
                    } else {
                        var f=tree.records[i]; if(f==null) continue;
                        var path=tree.path(i);
                        if (!prefix.isEmpty() && !prefix.equals("/") && !path.equals(prefix) && !path.startsWith(prefix+"/")) continue;
                        if(fields.size()==24) {Report.continuation(fields,i);break;}
                        add(fields,f.type()+" FCB "+i+" ← "+f.parent(),path);
                        continue;
                    }
                    if(fields.size()==24) {Report.continuation(fields,i);break;}
                    add(fields,""+i,value);
                }
            }
            case "integrity" -> {
                require(n==1 && storage.formatted());
                storage.inspect();
                identities.validate(tree);
                add(fields,"D01 / D02 / D03","OK");
            }
            default -> throw new IllegalArgumentException("Subcomando inspectFS desconocido");
        }
        return new Report(command,fields);
    }

    /**
     * Marca el papel físico de los bloques de una cadena.
     *
     * @param roles clasificación de los bloques
     * @param start posición inicial
     * @param ids identificadores que intervienen
     * @param role papel asignado
     */
    private static void mark(String[] roles,int start,List<Integer> ids,String role) {
        for (int id:ids) if(id>=start && id-start<roles.length) roles[id-start]=role;
    }

    /**
     * Valida la condición exigida por la consulta.
     *
     * @param valid condición que debe cumplirse
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Argumentos de inspección inválidos");
    }

    /**
     * Resume el estado del recurso en la Open File Table.
     *
     * @param fcbId identificador del FCB
     * @return estado de apertura del FCB
     */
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

    /**
     * Extrae el nombre final de la ruta.
     *
     * @param path ruta virtual del recurso
     * @return el nombre final de la ruta
     */
    private static String name(String path) {
        if (path.equals("/")) {
            return "/";
        }
        return path.substring(path.lastIndexOf('/') + 1);
    }

    /**
     * Obtiene la etiqueta del tipo de FCB.
     *
     * @param type tipo que selecciona la operación
     * @return la etiqueta del tipo de FCB
     */
    private static String typeName(Fcb.Type type) {
        return switch (type) {
            case FILE -> "archivo";
            case DIRECTORY -> "directorio";
            case SYMBOLIC_LINK -> "link";
        };
    }

    /**
     * Representa el timestamp para el informe.
     *
     * @param epochMillis instante en milisegundos desde Unix epoch
     * @return el timestamp para el informe
     */
    private static String time(long epochMillis) {
        return TIME.format(Instant.ofEpochMilli(epochMillis));
    }

    /**
     * Representa una cantidad de bytes con su equivalencia legible.
     *
     * @param bytes cantidad o contenido en bytes de la operación
     * @return una cantidad de bytes con su equivalencia legible
     */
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
