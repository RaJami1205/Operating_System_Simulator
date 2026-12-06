/*
 * Mantiene las Sessions y la Open File Table de un volumen montado. Coordina admisión, identidad,
 * acceso concurrente y cierre al desconectar clientes.
 */
package io.github.rajami1205.filesystem.application;

import io.github.rajami1205.filesystem.model.disk.CapacityExceeded;
import io.github.rajami1205.filesystem.model.disk.DirectoryEntry;
import io.github.rajami1205.filesystem.model.disk.Fcb;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.locks.ReentrantLock;
import static io.github.rajami1205.filesystem.application.RuntimeWire.*;

/**
 * Una instancia controla admisión, contextos de conexión y handles volátiles sobre un único
 * volumen montado.
 */
final class RuntimeServer implements AutoCloseable {
    enum Life { STARTING, INITIALIZING, READY, STOPPING, TERMINATED, FAULTED }
    enum State { CONNECTED, UNAUTHENTICATED, COMMAND, READER, EDITOR, CLOSED }
    record Handle(UUID id, UUID session, int fcb, boolean write, int uid, String origin, Instant opened) {}
    record Snapshot(Life lifecycle, int admitted, int authenticated, int handles, int distinctFiles) {}
    static final class Session {
        final UUID id=UUID.randomUUID();
        final Socket socket;
        State state=State.CONNECTED;
        OperationalFileSystem.Actor actor;
        int home=-1,cwd=-1;
        List<String> reportQuery;
        int reportNext,reportCwd,reportType;
        long reportRevision;
        UUID listToken;
        long listRevision;
        int listOffset;
        String listPath;
        boolean listRecursive;
        /**
         * Asocia una nueva Session al socket admitido.
         *
         * @param socket conexión con el peer
         */
        Session(Socket socket) { this.socket=socket; }
        /**
         * Codifica el contexto de la Session para el cliente.
         *
         * @return bytes del contexto de la Session para el cliente
         */
        byte[] snapshot() {
            var b=ByteBuffer.allocate(29); uuid(b,id);
            return b.put((byte)state.ordinal()).putInt(actor.uid()).putInt(home).putInt(cwd).array();
        }
    }
    final ReentrantLock lock=new ReentrantLock(true);
    private final java.util.concurrent.locks.Condition empty=lock.newCondition();
    private final Set<Session> sessions=new HashSet<>();
    private final Map<UUID,Handle> handles=new HashMap<>();
    private final OperationalFileSystem fs;
    final Discovery discovery;
    private final ServerSocket listener;
    private ScheduledFuture<?> grace;
    private long initialDeadline;
    private boolean published;
    private Life life=Life.STARTING;

    /**
     * Captura el estado del Runtime bajo su lock.
     *
     * @return estado capturado para la operación
     */
    Snapshot snapshot() {
        lock.lock();
        try {
            int authenticated=(int)sessions.stream().filter(s->s.actor!=null).count();
            int distinctFiles=(int)handles.values().stream().map(Handle::fcb).distinct().count();
            return new Snapshot(life,sessions.size(),authenticated,handles.size(),distinctFiles);
        } finally { lock.unlock(); }
    }

    /**
     * Configura el servidor para el volumen montado y la instancia indicada.
     *
     * @param fs File System montado
     * @param instance UUID de la instancia del Runtime
     * @throws IOException si falla la operación de entrada o salida
     */
    RuntimeServer(OperationalFileSystem fs,UUID instance) throws IOException {
        this.fs=fs;
        life=Life.INITIALIZING;
        var owner=fs.owner();
        listener=new ServerSocket();
        try {
            listener.bind(new InetSocketAddress(Discovery.LOOPBACK,0),32);
            discovery=new Discovery(owner.path(),owner.uuid(),instance,ProcessHandle.current().pid(),listener.getLocalPort(),nonce());
        } catch(IOException | RuntimeException e) { RuntimeWire.close(listener); throw e; }
    }
    /**
     * Publica el anuncio de la instancia.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
    void publish() throws IOException {
        lock.lock();
        try {
            discovery.publish(); published=true; life=Life.READY;
            initialDeadline=deadline(10);
            grace=until(initialDeadline,()->Thread.startVirtualThread(()->{
                lock.lock();
                try { if(sessions.isEmpty() && life==Life.READY) stop(false); }
                finally { lock.unlock(); }
            }));
        } finally { lock.unlock(); }
    }
    /**
     * Acepta conexiones y coordina el cierre de la instancia.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
    void serve() throws IOException {
        while(!listener.isClosed()) {
            Socket socket;
            try { socket=listener.accept(); }
            catch(SocketException e) { if(listener.isClosed()) return; throw e; }
            Session session=admit(socket);
            if(session==null) { reject(socket); continue; }
            Thread.startVirtualThread(()->handle(session));
        }
    }
    // El acceptor envía un rechazo acotado sin reservar otro worker o slot.
    /**
     * Rechaza la conexión pendiente.
     *
     * @param socket conexión con el peer
     */
    private void reject(Socket socket) {
        int code;
        lock.lock();
        try { code=life==Life.READY ? CONNECTION_LIMIT : RUNTIME_STOPPING; }
        finally { lock.unlock(); }
        var cancel=until(System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(200),
                ()->RuntimeWire.close(socket));
        try(socket; var hello=read(socket.getInputStream(),0,0,t->t==HELLO)) {
            send(socket.getOutputStream(),ERROR,hello.id(),RuntimeClient.error(code,0));
        } catch(IOException ignored) {
            // Un HELLO parcial carece de correlación segura.
        } finally { cancel.cancel(false); }
    }
    /**
     * Reserva capacidad para una conexión entrante.
     *
     * @param socket conexión con el peer
     * @return Session asociada a la conexión
     */
    Session admit(Socket socket) {
        lock.lock();
        try {
            if(life==Life.READY && initialDeadline!=0 && System.nanoTime()-initialDeadline>=0) stop(false);
            if(life!=Life.READY || sessions.size()>=32) return null;
            var s=new Session(socket);
            sessions.add(s);
            initialDeadline=0;
            grace.cancel(false);
            return s;
        } finally { lock.unlock(); }
    }
    /**
     * Solicita la parada del servidor.
     *
     * @param fault indica si la parada se debe a un fallo
     */
    private void stop(boolean fault) {
        life=fault ? Life.FAULTED : Life.STOPPING;
        RuntimeWire.close(listener);
        for(Session s:sessions) RuntimeWire.close(s.socket);
    }
    /**
     * Retira la conexión y libera sus handles.
     *
     * @param s Session de la conexión
     */
    void disconnect(Session s) {
        lock.lock();
        try {
            if(!sessions.remove(s)) return;
            handles.values().removeIf(h->h.session().equals(s.id));
            s.actor=null; s.home=s.cwd=-1; s.state=State.CLOSED;
            if(sessions.isEmpty()) {
                if(life==Life.READY) stop(false);
                empty.signalAll();
            }
        } finally { lock.unlock(); RuntimeWire.close(s.socket); }
    }
    /**
     * Comprueba que la Session permite la operación.
     *
     * @param s Session de la conexión
     * @throws RuntimeClient.Failure si el Runtime rechaza la solicitud
     */
    private void check(Session s) throws RuntimeClient.Failure {
        if(fs.faulted()) { stop(true); throw new RuntimeClient.Failure(STORAGE_FAULTED,0); }
        if(life!=Life.READY || !sessions.contains(s) || s.socket.isClosed())
            throw new RuntimeClient.Failure(RUNTIME_STOPPING,0);
    }
    /**
     * Adquiere un handle compatible con el estado de apertura.
     *
     * @param s Session de la conexión
     * @param path ruta virtual del recurso
     * @param write indica si se requiere escritura
     * @return handle de la conexión
     * @throws IOException si falla la operación de entrada o salida
     * @throws SecurityException si el Actor carece del acceso requerido
     */
    Handle acquire(Session s,String path,boolean write) throws IOException {
        lock.lock();
        try {
            check(s);
            if(s.state!=State.COMMAND) throw new SecurityException();
            int fcb=fs.regularFile(s.actor,s.cwd,path,write);
            for(var h:handles.values()) if(h.fcb()==fcb && (h.write() || write))
                throw new RuntimeClient.Failure(FILE_IN_USE,0);
            var h=new Handle(UUID.randomUUID(),s.id,fcb,write,s.actor.uid(),path,Instant.now());
            handles.put(h.id(),h); return h;
        } finally { lock.unlock(); }
    }
    /**
     * Busca el handle asociado a la conexión.
     *
     * @param s Session de la conexión
     * @param id UUID del handle
     * @return handle de la conexión
     * @throws SecurityException si el Actor carece del acceso requerido
     */
    Handle lookup(Session s,UUID id) {
        lock.lock();
        try {
            var h=handles.get(id);
            if(h==null || !sessions.contains(s) || !h.session().equals(s.id)) throw new SecurityException();
            return h;
        } finally { lock.unlock(); }
    }
    /**
     * Libera el handle de la conexión propietaria.
     *
     * @param s Session de la conexión
     * @param id UUID del handle
     */
    void release(Session s,UUID id) {
        lock.lock();
        try { if(handles.containsKey(id)) { lookup(s,id); handles.remove(id); } }
        finally { lock.unlock(); }
    }
    /**
     * Comprueba si el estado de la Session admite el tipo de solicitud.
     *
     * @param state estado de la Session
     * @param t tipo de solicitud
     * @return true si el estado de la Session permite la solicitud
     */
    private static boolean permitted(State state,int t) {
        if(t==EXIT) return true;
        if(state==State.UNAUTHENTICATED) return t==LOGIN;
        if(state==State.READER) return t==READ_RANGE || t==CLOSE;
        if(state==State.EDITOR) return t==READ_RANGE || t==SAVE || t==CLOSE;
        if(state!=State.COMMAND) return false;
        return t==GET_SESSION || t==SET_CWD || t==SWITCH_IDENTITY
                || t==GET_PROFILE || t==USERADD || t==GROUPADD || t==PASSWD
                || t==OPEN_READ || t==OPEN_EDIT || t==FILES_OPEN
                || resourceOperation(t) || view(t);
    }
    /**
     * Reconoce los tipos de solicitud de informes.
     *
     * @param type tipo que selecciona la operación
     * @return true para una solicitud de informe
     */
    private static boolean view(int type) {
        return type==INFO || type==VIEW_FCB || type==INSPECT || type==FCB_PAGE || type==OFT_REPORT;
    }
    /**
     * Reconoce solicitudes de operaciones sobre recursos.
     *
     * @param type tipo que selecciona la operación
     * @return true para operaciones sobre recursos
     */
    private static boolean resourceOperation(int type) {
        return type==LIST_PAGE || type==MKDIR || type==TOUCH || type==LIST || type==REMOVE || type==MOVE || type==WHEREIS
                || type==LINK || type==CHMOD || type==CHOWN || type==CHGRP;
    }
    /**
     * Clasifica las solicitudes que mutan el volumen.
     *
     * @param type tipo que selecciona la operación
     * @return true si la solicitud modifica el estado persistente
     */
    private static boolean mutation(int type) {
        return type==USERADD || type==GROUPADD || type==PASSWD
                || type==MKDIR || type==TOUCH || type==REMOVE || type==MOVE
                || type==LINK || type==CHMOD || type==CHOWN || type==CHGRP || type==SAVE;
    }
    /**
     * Determina el tipo de respuesta a la solicitud.
     *
     * @param requestType tipo del frame recibido
     * @return tipo OSIP de la respuesta
     */
    private static int replyType(int requestType) {
        if(requestType==EXIT || mutation(requestType)) return OK;
        if(requestType==GET_PROFILE) return PROFILE;
        if(requestType==LIST_PAGE) return LIST_ROWS;
        if(requestType==LIST) return LISTING;
        if(requestType==WHEREIS) return MATCHES;
        if(requestType==OPEN_READ || requestType==OPEN_EDIT) return OPENED;
        if(requestType==READ_RANGE) return DATA;
        if(requestType==CLOSE) return OK;
        if(requestType==FILES_OPEN) return OPEN_FILES;
        if(view(requestType)) return REPORT;
        return SESSION;
    }
    /**
     * Obtiene el Actor autenticado de la conexión. Valida la Session bajo el lock del Runtime. La KDF
     * se ejecuta fuera del lock.
     *
     * @param s Session de la conexión
     * @param type tipo que selecciona la operación
     * @return identidad autenticada
     * @throws IOException si falla la operación de entrada o salida
     */
    private OperationalFileSystem.Actor actorFor(Session s,int type) throws IOException {
        return coordinate(s,()->{
            if(!permitted(s.state,type)) throw new Protocol();
            return s.actor;
        });
    }
    /**
     * Coordina la creación del usuario y sus credenciales.
     *
     * @param s Session de la conexión
     * @param b buffer de datos binarios
     * @return payload de confirmación del alta
     * @throws IOException si falla la operación de entrada o salida
     */
    private byte[] createUser(Session s,ByteBuffer b) throws IOException {
        String username=text(b,MAX_NAME);
        String group=text(b,MAX_NAME);
        String fullName=text(b,MAX_FULL_NAME);
        char[] password=chars(b,MAX_PASSWORD);
        char[] confirmation=null;
        try {
            confirmation=chars(b,MAX_PASSWORD);
            end(b);
            var actor=actorFor(s,USERADD);
            String primaryGroup=group.isEmpty() ? null : group;
            fs.createUser(actor,username,fullName,primaryGroup,password,confirmation,lock);
            return EMPTY;
        } finally {
            Arrays.fill(password,'\0');
            if(confirmation!=null) Arrays.fill(confirmation,'\0');
        }
    }
    /**
     * Coordina el cambio de contraseña de la Session.
     *
     * @param s Session de la conexión
     * @param b buffer de datos binarios
     * @return payload de confirmación del cambio
     * @throws IOException si falla la operación de entrada o salida
     */
    private byte[] changePassword(Session s,ByteBuffer b) throws IOException {
        String target=text(b,MAX_NAME);
        char[] current=chars(b,MAX_PASSWORD);
        char[] password=null;
        char[] confirmation=null;
        try {
            password=chars(b,MAX_PASSWORD);
            confirmation=chars(b,MAX_PASSWORD);
            end(b);
            var actor=actorFor(s,PASSWD);
            fs.changePassword(actor,target,current,password,confirmation,lock);
            return EMPTY;
        } finally {
            Arrays.fill(current,'\0');
            if(password!=null) Arrays.fill(password,'\0');
            if(confirmation!=null) Arrays.fill(confirmation,'\0');
        }
    }
    /**
     * Codifica el perfil autorizado.
     *
     * @param s Session de la conexión
     * @return bytes del perfil autorizado
     * @throws IOException si falla la operación de entrada o salida
     */
    private byte[] profile(Session s) throws IOException {
        var profile=fs.profile(s.actor,s.cwd);
        var b=ByteBuffer.allocate(34+130+4+34+66+4098);
        putText(b,CharBuffer.wrap(profile.username()),MAX_NAME);
        putText(b,CharBuffer.wrap(profile.fullName()),MAX_FULL_NAME);
        b.putInt(profile.uid());
        putText(b,CharBuffer.wrap(profile.group()),MAX_NAME);
        putText(b,CharBuffer.wrap(profile.volume()),MAX_VOLUME);
        putText(b,CharBuffer.wrap(profile.cwdPath()),MAX_PATH);
        return used(b);
    }
    /**
     * Procesa la solicitud bajo las reglas de la Session.
     *
     * @param s Session de la conexión
     * @param type tipo que selecciona la operación
     * @param b buffer de datos binarios
     * @return payload de la respuesta a la solicitud
     * @throws IOException si falla la operación de entrada o salida
     */
    byte[] execute(Session s,int type,ByteBuffer b) throws IOException {
        if(type==LOGIN || type==SWITCH_IDENTITY) {
            String name=text(b,32); char[] password=chars(b,512);
            try {
                end(b);
                return fs.authenticate(name,password,lock,(actor,home)->{
                    check(s);
                    if(!permitted(s.state,type)) throw new Protocol();
                    if(handles.values().stream().anyMatch(h->h.session().equals(s.id)))
                        throw new RuntimeClient.Failure(FILE_IN_USE,0);
                    int cwd;
                    try { cwd=fs.directory(actor,home,"."); }
                    catch(SecurityException denied) {
                        try { cwd=fs.directory(actor,0,"/"); }
                        catch(SecurityException inaccessible) { throw new RuntimeClient.Failure(ACCESS_DENIED,0); }
                    }
                    s.listToken=null;
                    s.reportQuery=null;
                    s.actor=actor; s.home=home; s.cwd=cwd; s.state=State.COMMAND;
                    return s.snapshot();
                });
            } catch(SecurityException e) { throw new RuntimeClient.Failure(AUTH_FAILED,0); }
            finally { Arrays.fill(password,'\0'); }
        }
        if(type==USERADD) return createUser(s,b);
        if(type==PASSWD) return changePassword(s,b);
        return coordinate(s,()->{
            if(!permitted(s.state,type)) throw new Protocol();
            if(type==SET_CWD) {
                String path=text(b,4096); end(b); s.cwd=fs.directory(s.actor,s.cwd,path); s.listToken=null;
            } else if(type==GROUPADD) {
                String name=text(b,MAX_NAME);
                end(b);
                fs.createGroup(s.actor,name);
                return EMPTY;
            } else if(resourceOperation(type)) {
                return runResourceOperation(s,type,b);
            } else if(type==OPEN_READ || type==OPEN_EDIT || type==READ_RANGE || type==SAVE
                    || type==CLOSE || type==FILES_OPEN) {
                return runFileAccess(s,type,b);
            } else if(view(type)) {
                return Report.encode(runView(s,type,b));
            } else end(b);
            if(type==GET_PROFILE) return profile(s);
            return type==EXIT ? EMPTY : s.snapshot();
        });
    }
    /**
     * Despacha las operaciones de recursos. El lock mantiene coherentes la Open File Table, los CWD y
     * la operación de almacenamiento.
     *
     * @param s Session de la conexión
     * @param type tipo que selecciona la operación
     * @param b buffer de datos binarios
     * @return payload de respuesta a la operación sobre recursos
     * @throws IOException si falla la operación de entrada o salida
     */
    private byte[] runResourceOperation(Session s,int type,ByteBuffer b) throws IOException {
        switch(type) {
            case MKDIR -> {
                if(b.remaining()<2) throw new Protocol();
                int count=Short.toUnsignedInt(b.getShort());
                if(count==0) throw new Protocol();
                var paths=new ArrayList<String>(count);
                for(int i=0;i<count;i++) {
                    paths.add(text(b,MAX_PATH));
                }
                end(b);
                fs.makeDirectories(s.actor,s.cwd,paths);
                return EMPTY;
            }
            case TOUCH -> {
                String path=text(b,MAX_PATH);
                end(b);
                fs.create(s.actor,s.cwd,path,Fcb.Type.FILE);
                return EMPTY;
            }
            case LIST, LIST_PAGE -> {
                boolean recursive=recursiveFlag(b);
                String path=text(b,MAX_PATH);
                UUID token=type==LIST_PAGE ? uuid(b) : Bootstrap.ZERO;
                end(b);
                return listingPage(s,path,recursive,token,type==LIST_PAGE);
            }
            case REMOVE -> {
                boolean recursive=recursiveFlag(b);
                String path=text(b,MAX_PATH);
                end(b);
                fs.remove(s.actor,s.cwd,path,recursive,inUse());
                return EMPTY;
            }
            case MOVE -> {
                String source=text(b,MAX_PATH);
                String destination=text(b,MAX_PATH);
                end(b);
                fs.move(s.actor,s.cwd,source,destination);
                return EMPTY;
            }
            case WHEREIS -> {
                String name=text(b,MAX_ENTRY_NAME);
                String path=text(b,MAX_PATH);
                end(b);
                return encodeMatches(fs.whereis(s.actor,s.cwd,name,path));
            }
            case LINK -> {
                String target=text(b,MAX_PATH);
                String link=text(b,MAX_PATH);
                end(b);
                fs.link(s.actor,s.cwd,target,link);
                return EMPTY;
            }
            case CHMOD -> {
                int mode=Byte.toUnsignedInt(b.get());
                if(mode>077) throw new Protocol();
                String path=text(b,MAX_PATH);
                end(b);
                fs.changeMode(s.actor,s.cwd,mode,path);
                return EMPTY;
            }
            case CHOWN, CHGRP -> {
                boolean recursive=recursiveFlag(b);
                String name=text(b,MAX_NAME);
                String path=text(b,MAX_PATH);
                end(b);
                if(type==CHOWN) fs.changeOwner(s.actor,s.cwd,name,path,recursive);
                else fs.changeGroup(s.actor,s.cwd,name,path,recursive);
                return EMPTY;
            }
            default -> throw new Protocol();
        }
    }
    /**
     * Atiende lecturas, guardados y operaciones sobre handles. El lock mantiene coherentes el handle,
     * la Session y la lectura del almacenamiento.
     *
     * @param s Session de la conexión
     * @param type tipo que selecciona la operación
     * @param b buffer de datos binarios
     * @return payload correspondiente a la operación sobre el handle
     * @throws IOException si falla la operación de entrada o salida
     * @throws SecurityException si el Actor carece del acceso requerido
     */
    private byte[] runFileAccess(Session s,int type,ByteBuffer b) throws IOException {
        switch(type) {
            case OPEN_READ, OPEN_EDIT -> {
                String path=text(b,MAX_PATH);
                end(b);
                boolean edit=type==OPEN_EDIT;
                var handle=acquire(s,path,edit);
                s.state=edit ? State.EDITOR : State.READER;
                var reply=ByteBuffer.allocate(16);
                uuid(reply,handle.id());
                return reply.array();
            }
            case SAVE -> {
                var handle=lookup(s,uuid(b));
                if(!handle.write()) throw new SecurityException();
                byte[] content=new byte[b.remaining()];
                b.get(content);
                fs.writeOpened(s.actor,handle.fcb(),content);
                return EMPTY;
            }
            case READ_RANGE -> {
                var handle=lookup(s,uuid(b));
                long offset=b.getLong();
                int length=b.getInt();
                end(b);
                if(length<1 || length>MAX_READ) throw new Protocol();
                return fs.readOpened(s.actor,handle.fcb(),offset,length);
            }
            case CLOSE -> {
                var handle=lookup(s,uuid(b));
                end(b);
                handles.remove(handle.id());
                s.state=State.COMMAND;
                return EMPTY;
            }
            case FILES_OPEN -> {
                end(b);
                return encodeOpenFiles(openFileCount());
            }
            default -> throw new Protocol();
        }
    }
    /**
     * Despacha las consultas de inspección. El lock permite que la vista refleje el mismo estado del
     * Runtime.
     *
     * @param s Session de la conexión
     * @param type tipo que selecciona la operación
     * @param b buffer de datos binarios
     * @return informe con sus campos ordenados
     * @throws IOException si falla la operación de entrada o salida
     * @throws SecurityException si el Actor carece del acceso requerido
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    private Report runView(Session s,int type,ByteBuffer b) throws IOException {
        switch(type) {
            case OFT_REPORT -> {
                if (b.getInt()!=0) throw new Protocol();
                end(b);
                var fields=new ArrayList<Report.Field>();
                fields.add(new Report.Field("Total de archivos abiertos",String.valueOf(openFileCount())));
                if (s.actor.uid()==0) for (var h : handles.values())
                    fields.add(new Report.Field("FCB "+h.fcb()+" "+(h.write()?"WRITE":"READ")+" UID "+h.uid()
                            +" sesión "+h.session()+" "+h.opened(), h.origin()));
                return new Report("Archivos abiertos",fields);
            }
            case INSPECT, FCB_PAGE -> {
                if (type==INSPECT && s.actor.uid()!=0) throw new SecurityException("Se requiere root");
                int page=b.getInt();
                var args=new ArrayList<String>();
                if(type==FCB_PAGE) args.add(text(b,MAX_PATH));
                else {
                    int count=Byte.toUnsignedInt(b.get());
                    if(count<1 || count>3) throw new Protocol();
                    for(int i=0;i<count;i++) args.add(text(b,MAX_PATH));
                }
                end(b);
                if(page!=0 && (page!=s.reportNext || type!=s.reportType || !args.equals(s.reportQuery)
                        || s.reportCwd!=s.cwd || fs.revision()!=s.reportRevision))
                    throw new IllegalArgumentException("Informe caducado");
                Report report;
                if(type==FCB_PAGE) report=fs.viewFcb(s.actor,s.cwd,args.getFirst(),openHandles(),page);
                else if(args.getFirst().equals("sessions") || args.getFirst().equals("runtime")) {
                    if(args.size()!=1) throw new IllegalArgumentException("Sobran argumentos");
                    var fields=new ArrayList<Report.Field>();
                    if(args.getFirst().equals("runtime")) {
                        var state=snapshot();
                        fields.add(new Report.Field("Estado",state.lifecycle().name()));
                        fields.add(new Report.Field("Admitidas",String.valueOf(state.admitted())));
                        fields.add(new Report.Field("Autenticadas",String.valueOf(state.authenticated())));
                        fields.add(new Report.Field("Handles",String.valueOf(state.handles())));
                        fields.add(new Report.Field("Archivos abiertos",String.valueOf(state.distinctFiles())));
                    } else for(var session:sessions)
                        fields.add(new Report.Field(session.id.toString(),session.state+" UID "
                                +(session.actor==null?"—":session.actor.uid())+" CWD FCB "+session.cwd));
                    report=new Report(args.getFirst(),fields);
                } else report=fs.inspect(s.actor,s.cwd,args,page,openHandles());
                s.reportNext=report.next();
                s.reportQuery=s.reportNext==0 ? null : List.copyOf(args);
                s.reportRevision=fs.revision();
                s.reportCwd=s.cwd;
                s.reportType=type;
                return report;
            }
            case INFO -> {
                end(b);
                return fs.info(s.actor);
            }
            case VIEW_FCB -> {
                String path=text(b,MAX_PATH);
                end(b);
                return fs.viewFcb(s.actor,s.cwd,path,openHandles(),0);
            }
            default -> throw new Protocol();
        }
    }
    /**
     * Obtiene los handles visibles para la consulta. Handles vigentes para el estado de apertura de
     * viewFCB.
     *
     * @return handles vigentes
     */
    private List<FileSystemViews.OpenHandle> openHandles() {
        var openHandles=new ArrayList<FileSystemViews.OpenHandle>();
        for(Handle handle:handles.values()) {
            openHandles.add(new FileSystemViews.OpenHandle(handle.fcb(),handle.write()));
        }
        return openHandles;
    }
    /**
     * Cuenta archivos distintos abiertos. Todo Actor autenticado puede consultar el número de
     * archivos distintos con algún handle.
     *
     * @return archivos distintos abiertos
     */
    private int openFileCount() {
        var files=new HashSet<Integer>();
        for(Handle handle:handles.values()) {
            files.add(handle.fcb());
        }
        return files.size();
    }
    // Cantidad u32 de archivos abiertos distintos.
    /**
     * Codifica la vista de la Open File Table.
     *
     * @param files número de archivos distintos abiertos
     * @return bytes de la vista de la Open File Table
     */
    static byte[] encodeOpenFiles(int files) {
        return ByteBuffer.allocate(4).putInt(files).array();
    }
    /**
     * Lee y valida la opción de recursión.
     *
     * @param b buffer de datos binarios
     * @return true si se solicitó recursión
     * @throws Protocol si los campos incumplen el formato OSIP
     */
    private static boolean recursiveFlag(ByteBuffer b) throws Protocol {
        if(!b.hasRemaining()) throw new Protocol();
        int flags=Byte.toUnsignedInt(b.get());
        if(flags>1) throw new Protocol();
        return flags==1;
    }
    /**
     * Reúne los FCB abiertos y los CWD protegidos. Handles abiertos y CWD de todas las Sessions,
     * incluida la del solicitante.
     *
     * @return recursos protegidos por handles o CWD
     */
    private OperationalFileSystem.InUse inUse() {
        var openFiles=new HashSet<Integer>();
        for(var handle:handles.values()) {
            openFiles.add(handle.fcb());
        }
        var workingDirectories=new HashSet<Integer>();
        for(var session:sessions) {
            if(session.cwd>=0) workingDirectories.add(session.cwd);
        }
        return new OperationalFileSystem.InUse(openFiles,workingDirectories);
    }
    // Profundidad u16, flags u8 (bit 0 para acceso denegado), tipo D02 u8, modo u16, propietario, grupo, tamaño i64, mtime i64, nombre,
    // destino del link (vacío para los demás tipos).
    private static final int LISTED_FIXED=2+1+1+2+2+2+8+8+2+2;
    /**
     * Calcula el coste codificado de una fila.
     *
     * @param item fila del listado
     * @return longitud de la fila codificada en bytes
     */
    private static int listedBytes(OperationalFileSystem.Listed item) {
        return LISTED_FIXED + DirectoryEntry.utf8Length(item.owner(), MAX_NAME)
                + DirectoryEntry.utf8Length(item.group(), MAX_NAME)
                + DirectoryEntry.utf8Length(item.name(), MAX_PATH)
                + DirectoryEntry.utf8Length(item.target(), MAX_PATH);
    }

    int listingPageBytes = 64 * 1024; // Sólo el payload. OSIP escribe aparte su encabezado fijo.

    /**
     * Construye una página que cabe en el frame y valida la revisión.
     *
     * @param s Session de la conexión
     * @param path ruta virtual del recurso
     * @param recursive indica si se incluyen descendientes
     * @param token cursor de continuación
     * @param paged indica si se solicita paginación
     * @return bytes de una página que cabe en el frame y valida la revisión
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    private byte[] listingPage(Session s,String path,boolean recursive,UUID token,boolean paged) throws IOException {
        int skip = 0;
        if (!token.equals(Bootstrap.ZERO)) {
            if (!token.equals(s.listToken) || !path.equals(s.listPath) || recursive!=s.listRecursive
                    || s.listRevision!=fs.revision()) throw new IllegalArgumentException("Listado caducado");
            skip = s.listOffset;
        }
        int budget = paged ? listingPageBytes : 8*1024*1024;
        final int start = skip;
        class Page {
            final List<OperationalFileSystem.Listed> rows = new ArrayList<>();
            int seen, bytes = paged ? 20 : 4;
            boolean more;
            /**
             * Acepta una fila mientras quede espacio en la página.
             *
             * @param row fila que se incorpora
             * @return true si el recorrido puede continuar
             */
            boolean accept(OperationalFileSystem.Listed row) {
                if (seen++ < start) return true;
                int size = listedBytes(row);
                if (size > budget-bytes) { more=true; return false; }
                rows.add(row);
                bytes+=size;
                return true;
            }
        }
        var page = new Page();
        fs.visitListing(s.actor,s.cwd,path,recursive,page::accept);
        if (page.more && (!paged || page.rows.isEmpty())) throw new IllegalArgumentException("Página insuficiente");
        if (!paged) return encodeListing(page.rows);
        s.listToken = page.more ? UUID.randomUUID() : null;
        s.listOffset = start + page.rows.size();
        s.listPath = path;
        s.listRecursive = recursive;
        s.listRevision = fs.revision();
        var payload = ByteBuffer.allocate(page.bytes);
        uuid(payload,s.listToken==null ? Bootstrap.ZERO : s.listToken);
        payload.put(encodeListing(page.rows));
        return payload.array();
    }

    /**
     * Codifica el listado de recursos.
     *
     * @param items filas ordenadas
     * @return bytes del listado de recursos
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    static byte[] encodeListing(List<OperationalFileSystem.Listed> items) throws IOException {
        int capacity=4;
        for (var item : items) capacity=Math.addExact(capacity,listedBytes(item));
        if (capacity>8*1024*1024) throw new IllegalArgumentException("Listado demasiado grande");
        var b=ByteBuffer.allocate(capacity);
        b.putInt(items.size());
        for(var item:items) {
            b.putShort((short)item.depth());
            b.put((byte)(item.denied() ? 1 : 0));
            b.put((byte)(item.fcb().type().ordinal()+1));
            b.putShort((short)item.fcb().mode());
            putText(b,CharBuffer.wrap(item.owner()),MAX_NAME);
            putText(b,CharBuffer.wrap(item.group()),MAX_NAME);
            b.putLong(item.fcb().size());
            b.putLong(item.fcb().modified());
            putText(b,CharBuffer.wrap(item.name()),MAX_PATH);
            putText(b,CharBuffer.wrap(item.target()),MAX_PATH);
        }
        return used(b);
    }
    /**
     * Codifica las coincidencias de búsqueda.
     *
     * @param search resultados de la búsqueda
     * @return bytes de las coincidencias de búsqueda
     */
    static byte[] encodeMatches(OperationalFileSystem.Search search) {
        int limit=8*1024*1024;
        int size=9;
        boolean truncated=false;
        var encoded=new ArrayList<byte[]>();
        for(String path:search.paths()) {
            byte[] raw=path.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if(size+2+raw.length>limit) {
                truncated=true;
                break;
            }
            encoded.add(raw);
            size+=2+raw.length;
        }
        var b=ByteBuffer.allocate(size);
        b.put((byte)(truncated ? 1 : 0));
        b.putInt(search.skipped());
        b.putInt(encoded.size());
        for(byte[] raw:encoded) {
            b.putShort((short)raw.length).put(raw);
        }
        return b.array();
    }
    @FunctionalInterface
    interface Operation<T> {
        /**
         * Ejecuta la tarea de atención a la conexión.
         *
         * @return resultado producido por la operación
         * @throws IOException si falla la operación de entrada o salida
         */
        T run() throws IOException; }

    /**
     * Coordina el trabajo bajo el lock del Runtime.
     *
     * @param <T> tipo del resultado de la operación
     * @param s Session de la conexión
     * @param operation operación que se ejecuta
     * @return resultado producido por la operación
     * @throws IOException si falla la operación de entrada o salida
     */
    <T> T coordinate(Session s,Operation<T> operation) throws IOException {
        lock.lock();
        try {
            check(s);
            return operation.run();
        } finally {
            if(fs.faulted()) stop(true);
            lock.unlock();
        }
    }
    /**
     * Atiende el intercambio de frames del cliente.
     *
     * @param s Session de la conexión
     */
    private void handle(Session s) {
        try {
            long last=handshake(s.socket,discovery,false,deadline(10));
            lock.lock();
            try { check(s); s.state=State.UNAUTHENTICATED; } finally { lock.unlock(); }
            var in=s.socket.getInputStream(); var out=s.socket.getOutputStream();
            while(true) {
                State state=s.state;
                try(var f=read(in,last,0,t->permitted(state,t))) {
                    last=f.id();
                    if (!respond(s,f,out)) return;
                }
            }
        } catch(IOException | RuntimeException ignored) {
            // Los demás clientes no reciben secretos ni detalles de transporte.
        } finally {
            lock.lock();
            try { if(fs.faulted()) stop(true); } finally { lock.unlock(); }
            disconnect(s);
        }
    }
    /**
     * Envía la respuesta a la solicitud.
     *
     * @param s Session de la conexión
     * @param f frame recibido
     * @param out destino de escritura
     * @return indica si la conexión debe seguir atendiendo solicitudes
     * @throws IOException si falla la operación de entrada o salida
     */
    boolean respond(Session s, Frame f, OutputStream out) throws IOException {
        int reply=replyType(f.type());
        byte[] result;
        try { result=execute(s,f.type(),f.payload()); }
        catch(RuntimeClient.Failure e) {
            if (e.code == STORAGE_FAULTED) return false; // La comprobación anterior ya cerró todos los transportes.
            reply=ERROR; result=e.payload();
        }
        catch(Protocol e) { throw e; }
        catch(IOException e) {
            if(!mutation(f.type())) throw e;
            // Un Commit fallido puede quedar restaurado (resultado 1) o dejar el almacenamiento FAULTED (resultado 2).
            boolean faulted=fs.faulted();
            reply=ERROR;
            result=faulted ? RuntimeClient.error(STORAGE_FAULTED,2) : RuntimeClient.error(RUNTIME_UNAVAILABLE,1);
            if(faulted) {
                send(out,reply,f.id(),result);
                lock.lock();
                try { stop(true); } finally { lock.unlock(); }
                return false;
            }
        }
        catch(SecurityException e) { reply=ERROR; result=RuntimeClient.error(ACCESS_DENIED,0); }
        catch(DirectoryHierarchy.MissingEntry e) { reply=ERROR; result=RuntimeClient.error(NOT_FOUND,0); }
        catch(DirectoryHierarchy.AlreadyExists e) { reply=ERROR; result=RuntimeClient.error(ALREADY_EXISTS,0); }
        catch(DirectoryHierarchy.NotEmpty e) { reply=ERROR; result=RuntimeClient.error(NOT_EMPTY,0); }
        catch(OperationalFileSystem.ProtectedResource e) { reply=ERROR; result=RuntimeClient.error(PROTECTED,0); }
        catch(OperationalFileSystem.ResourceOpen e) { reply=ERROR; result=RuntimeClient.error(FILE_IN_USE,0); }
        catch(OperationalFileSystem.DirectoryInUse e) { reply=ERROR; result=RuntimeClient.error(CWD_IN_USE,0); }
        catch(CapacityExceeded e) { reply=ERROR; result=RuntimeClient.error(NO_SPACE,0); }
        catch(DirectoryHierarchy.DanglingLink e) { reply=ERROR; result=RuntimeClient.error(DANGLING_LINK,0); }
        catch(DirectoryHierarchy.LinkLoop e) { reply=ERROR; result=RuntimeClient.error(LINK_LOOP,0); }
        catch(DirectoryHierarchy.InvalidType e) { reply=ERROR; result=RuntimeClient.error(INVALID_TYPE,0); }
        catch(IllegalArgumentException e) { reply=ERROR; result=RuntimeClient.error(INVALID_REQUEST,0); }
        send(out,reply,f.id(),result);
        return f.type()!=EXIT;
    }

    /**
     * Cierra los recursos del servidor.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
    public void close() throws IOException {
        lock.lock();
        try {
            if(life==Life.TERMINATED) return;
            stop(life==Life.FAULTED);
            if(grace!=null) grace.cancel(false);
            while(!sessions.isEmpty()) empty.awaitUninterruptibly();
            try { if(published) discovery.removeOwn(); }
            finally { discovery.close(); life=Life.TERMINATED; }
        } finally { lock.unlock(); }
    }
}
