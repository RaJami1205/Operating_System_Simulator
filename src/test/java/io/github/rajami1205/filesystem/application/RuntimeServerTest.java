/*
 * Prueba la coordinación de Sessions y respuestas del servidor, con casos de autorización, fallos,
 * concurrencia, edición e inspección.
 */
package io.github.rajami1205.filesystem.application;

import io.github.rajami1205.filesystem.model.disk.*;
import io.github.rajami1205.filesystem.infrastructure.disk.VirtualDisk;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static io.github.rajami1205.filesystem.application.RuntimeWire.*;

class RuntimeServerTest {
    @TempDir Path dir;
    final char[] pass=" secret é".toCharArray();
    /**
     * Localiza la imagen temporal del escenario.
     *
     * @return ruta del archivo
     */
    Path path() { return dir.resolve("runtime.fs"); }
    /**
     * Crea el volumen del servidor de prueba.
     *
     * @return File System abierto
     * @throws IOException si falla la operación de entrada o salida
     */
    OperationalFileSystem create() throws IOException {
        return OperationalFileSystem.format(path(),new DiskGeometry(1<<20,512),"volume",pass,pass);
    }
    /**
     * Codifica las credenciales del cliente simulado.
     *
     * @param name nombre exacto que se procesa
     * @return vista del buffer binario
     * @throws IOException si falla la operación de entrada o salida
     */
    ByteBuffer credentials(String name) throws IOException {
        var b=ByteBuffer.allocate(548); putText(b,CharBuffer.wrap(name),32); putText(b,CharBuffer.wrap(pass),512);
        return b.flip();
    }
    /**
     * Establece la Session usada en el escenario.
     *
     * @param server RuntimeServer que atiende la solicitud de prueba
     * @param name nombre exacto que se procesa
     * @return Session asociada a la conexión
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    RuntimeServer.Session session(RuntimeServer server,String name) throws Exception {
        var s=server.admit(new Socket());
        s.state=RuntimeServer.State.UNAUTHENTICATED;
        server.execute(s,LOGIN,credentials(name)); return s;
    }
    /**
     * Verifica que handles y contextos pertenecen a su conexión.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void handlesAndContextsAreConnectionBound() throws Exception {
        try(var fs=create()) {
            var root=fs.authenticate("root",pass);
            fs.createUser(root,"alice","Alice",null,pass,pass);
            fs.create(root,0,"/private",Fcb.Type.FILE);
        }
        byte[] before=Files.readAllBytes(path());
        try(var fs=OperationalFileSystem.mount(path()); var server=new RuntimeServer(fs,UUID.randomUUID())) {
            server.publish();
            var a=session(server,"root"); var b=session(server,"root"); var c=session(server,"alice");
            try {
                var first=server.acquire(a,"/private",false); server.acquire(b,"/private",false);
                assertEquals(new RuntimeServer.Snapshot(RuntimeServer.Life.READY,3,3,2,1),server.snapshot());
                assertEquals(FILE_IN_USE,assertThrows(RuntimeClient.Failure.class,()->server.acquire(a,"/private",true)).code);
                assertThrows(SecurityException.class,()->server.release(b,first.id()));
                assertThrows(SecurityException.class,()->server.acquire(c,"/private",false));
                assertEquals(FILE_IN_USE,assertThrows(RuntimeClient.Failure.class,()->server.execute(a,SWITCH_IDENTITY,credentials("alice"))).code);
                server.release(a,first.id()); server.release(a,first.id()); server.disconnect(b);
                var writer=server.acquire(a,"/private",true);
                assertEquals(FILE_IN_USE,assertThrows(RuntimeClient.Failure.class,()->server.acquire(a,"/private",false)).code);
                server.release(a,writer.id());
                server.execute(a,SWITCH_IDENTITY,credentials("alice")); assertEquals(c.home,a.cwd);
            } finally { server.disconnect(a); server.disconnect(b); server.disconnect(c); }
            try(var stopped=new Socket()) { assertNull(server.admit(stopped)); }
        }
        assertArrayEquals(before,Files.readAllBytes(path()));
    }
    /**
     * Codifica los campos de texto de la solicitud.
     *
     * @param values valores del escenario
     * @return vista del buffer binario
     * @throws IOException si falla la operación de entrada o salida
     */
    ByteBuffer texts(String... values) throws IOException {
        var b=ByteBuffer.allocate(2048);
        for(String value:values) putText(b,CharBuffer.wrap(value),512);
        return b.flip();
    }
    /**
     * Comprueba autorización de perfiles y comandos de identidad en el servidor.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void profileAndIdentityCommandsAreAuthorizedByTheServer() throws Exception {
        try(var ignored=create()) {}
        String password=new String(pass);
        try(var fs=OperationalFileSystem.mount(path()); var server=new RuntimeServer(fs,UUID.randomUUID())) {
            server.publish();
            var root=session(server,"root");
            try {
                var profile=ByteBuffer.wrap(server.execute(root,GET_PROFILE,ByteBuffer.allocate(0)));
                assertEquals("root",text(profile,MAX_NAME));
                assertEquals("root",text(profile,MAX_FULL_NAME));
                assertEquals(0,profile.getInt());
                assertEquals("root",text(profile,MAX_NAME));
                assertEquals("volume",text(profile,MAX_VOLUME));
                assertEquals("/root",text(profile,MAX_PATH));
                end(profile);

                assertEquals(0,server.execute(root,GROUPADD,texts("profes")).length);
                assertThrows(IllegalArgumentException.class,()->server.execute(root,GROUPADD,texts("profes")));
                server.execute(root,USERADD,texts("alice","profes","Alice A",password,password));
                assertThrows(IllegalArgumentException.class,
                        ()->server.execute(root,USERADD,texts("bob","nogroup","Bob",password,password)));

                var alice=session(server,"alice");
                try {
                    var aliceProfile=ByteBuffer.wrap(server.execute(alice,GET_PROFILE,ByteBuffer.allocate(0)));
                    assertEquals("alice",text(aliceProfile,MAX_NAME));
                    assertEquals("Alice A",text(aliceProfile,MAX_FULL_NAME));
                    assertEquals(1,aliceProfile.getInt());
                    assertEquals("profes",text(aliceProfile,MAX_NAME));
                    text(aliceProfile,MAX_VOLUME);
                    assertEquals("/user/alice",text(aliceProfile,MAX_PATH));
                    assertThrows(SecurityException.class,
                            ()->server.execute(alice,USERADD,texts("carol","","Carol",password,password)));
                    assertThrows(SecurityException.class,()->server.execute(alice,GROUPADD,texts("hackers")));
                    assertThrows(SecurityException.class,()->server.execute(alice,PASSWD,texts("root","","x","x")));
                    assertThrows(SecurityException.class,()->server.execute(alice,PASSWD,texts("alice","wrong","n1","n1")));
                    server.execute(alice,PASSWD,texts("alice",password,"n1","n1"));
                } finally { server.disconnect(alice); }
                server.execute(root,PASSWD,texts("alice","","n2","n2"));
                assertNotNull(fs.authenticate("alice","n2".toCharArray()));
            } finally { server.disconnect(root); }
        }
    }
    /**
     * Verifica que la derivación de credenciales libera el lock del Runtime.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void useraddDerivesCredentialsWithoutHoldingTheRuntimeLock() throws Exception {
        try(var ignored=create()) {}
        var armed=new AtomicBoolean(); var paused=new CountDownLatch(1); var resume=new CountDownLatch(1);
        String password=new String(pass);
        try(var fs=OperationalFileSystem.mount(path(),step->{
            if(step==IndexedStorage.Step.CREDENTIAL_SNAPSHOT && armed.compareAndSet(true,false)) {
                paused.countDown();
                try { if(!resume.await(8,TimeUnit.SECONDS)) throw new IOException("Test deadline"); }
                catch(InterruptedException e) { throw new IOException(e); }
            }
        });var server=new RuntimeServer(fs,UUID.randomUUID());var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            server.publish();
            var creator=session(server,"root"); var other=session(server,"root");
            try {
                armed.set(true);
                var creation=pool.submit(()->server.execute(creator,USERADD,texts("dave","","Dave",password,password)));
                assertTrue(paused.await(5,TimeUnit.SECONDS));
                assertEquals(29,pool.submit(()->server.execute(other,GET_SESSION,ByteBuffer.allocate(0))).get(3,TimeUnit.SECONDS).length);
                resume.countDown();
                creation.get(10,TimeUnit.SECONDS);
                assertNotNull(fs.authenticate("dave",pass));
            } finally { resume.countDown(); server.disconnect(creator); server.disconnect(other); }
        }
    }
    /**
     * Comprueba que las admisiones pendientes consumen capacidad.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void pendingAdmissionsConsumeCapacity() throws Exception {
        try(var fs=create(); var server=new RuntimeServer(fs,UUID.randomUUID())) {
            server.publish(); var pending=new ArrayList<RuntimeServer.Session>();
            try {
                for(int i=0;i<32;i++) pending.add(Objects.requireNonNull(server.admit(new Socket())));
                try(var overflow=new Socket()) { assertNull(server.admit(overflow)); }
            } finally { pending.forEach(server::disconnect); }
            try(var stopped=new Socket()) { assertNull(server.admit(stopped)); }
        }
    }

    /**
     * Verifica la decisión coherente entre última desconexión y nueva admisión.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void lastDisconnectAndAdmissionHaveOneConsistentWinner() throws Exception {
        try(var fs=create(); var server=new RuntimeServer(fs,UUID.randomUUID());
                var pool=Executors.newVirtualThreadPerTaskExecutor(); var socket=new Socket()) {
            server.publish();
            var original=server.admit(new Socket());
            var start=new CyclicBarrier(2);
            var arriving=pool.submit(()->{ start.await(3,TimeUnit.SECONDS); return server.admit(socket); });
            start.await(3,TimeUnit.SECONDS);
            server.disconnect(original);
            var next=arriving.get(5,TimeUnit.SECONDS);
            if(next!=null) {
                try { assertEquals(RuntimeServer.State.CONNECTED,next.state); }
                finally { server.disconnect(next); }
            }
            try(var stopped=new Socket()) { assertNull(server.admit(stopped)); }
        }
    }
    /**
     * Comprueba que una modificación concurrente impide publicar datos obsoletos.
     *
     * @param disconnect indica si se simula desconexión
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void concurrentChangeDuringUnlockedPreparationPreventsPublication(boolean disconnect) throws Exception {
        try(var ignored=create()) {}
        var armed=new AtomicBoolean(); var paused=new CountDownLatch(1); var resume=new CountDownLatch(1);
        try(var fs=OperationalFileSystem.mount(path(),step->{
            if(step==IndexedStorage.Step.CREDENTIAL_SNAPSHOT && armed.compareAndSet(true,false)) {
                paused.countDown();
                try { if(!resume.await(8,TimeUnit.SECONDS)) throw new IOException("Test deadline"); }
                catch(InterruptedException e) { throw new IOException(e); }
            }
        });var server=new RuntimeServer(fs,UUID.randomUUID());var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            server.publish();
            var root=session(server,"root"); var pending=server.admit(new Socket());
            pending.state=RuntimeServer.State.UNAUTHENTICATED; armed.set(true);
            try {
                var authentication=pool.submit(()->server.execute(pending,LOGIN,credentials("root")));
                assertTrue(paused.await(5,TimeUnit.SECONDS));
                assertEquals(29,pool.submit(()->server.execute(root,GET_SESSION,ByteBuffer.allocate(0))).get(3,TimeUnit.SECONDS).length);
                if(disconnect) server.disconnect(pending);
                else fs.changePassword(root.actor,"root",pass,new char[]{'x'},new char[]{'x'});
                resume.countDown();
                var failure=assertThrows(ExecutionException.class,()->authentication.get(5,TimeUnit.SECONDS));
                assertEquals(disconnect ? RUNTIME_STOPPING : AUTH_FAILED,
                        assertInstanceOf(RuntimeClient.Failure.class,failure.getCause()).code);
                assertNull(pending.actor);
            } finally { resume.countDown(); server.disconnect(root); server.disconnect(pending); }
        }
    }
    /**
     * Verifica el plazo absoluto aunque sólo llegue una parte del encabezado.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void absoluteHandshakeDeadlineDespitePartialHeader() throws Exception {
        try(var listener=new ServerSocket(0,1,Discovery.LOOPBACK);
            var client=new Socket(Discovery.LOOPBACK,listener.getLocalPort()); var accepted=listener.accept();
            var d=new Discovery(path(),UUID.randomUUID(),UUID.randomUUID(),1,listener.getLocalPort(),nonce());
            var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            client.getOutputStream().write(0x4f);
            var stalled=pool.submit(()->handshake(accepted,d,false,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(200)));
            assertInstanceOf(IOException.class,assertThrows(ExecutionException.class,()->stalled.get(3,TimeUnit.SECONDS)).getCause());
            assertTrue(accepted.isClosed());
        }
    }

    /**
     * Comprueba la clasificación del fallo según el resultado real del Rollback.
     *
     * @param failRollback indica si se inyecta un fallo de Rollback
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void formatFailureResultUsesActualRollbackOutcome(boolean failRollback) throws Exception {
        var failure=assertThrows(IOException.class,()->OperationalFileSystem.format(path(),
                new DiskGeometry(1<<20,512),"v",pass,pass,step->{
                    if(step==IndexedStorage.Step.FLUSH || failRollback && step==IndexedStorage.Step.RESTORE_FLUSH)
                        throw new IOException("Injected");
                }));
        assertEquals(failRollback ? 3 : 2,RuntimeMain.formatFailure(failure));
        try(var disk=VirtualDisk.open(path())) { assertFalse(disk.formatted()); }
    }

    /**
     * Verifica Execute, fallback del HOME y conservación de identidad ante fallo.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void directoryExecuteHomeFallbackAndFailedSwitch() throws Exception {
        int home;
        try(var fs=create()) {
            var root=fs.authenticate("root",pass);
            home=fs.createUser(root,"alice","Alice",null,pass,pass).home();
        }
        for(boolean rootAccessible:new boolean[]{true,false}) {
            try(var disk=VirtualDisk.open(path())) {
                int block=disk.geometry().fcbStart();
                byte[] page=disk.readBlock(block);
                var b=ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN);
                b.putShort(2,(short)(rootAccessible ? 071 : 070));
                b.putShort(2*128+2,(short)070);
                disk.writeBlock(block,page);
            }
            try(var fs=OperationalFileSystem.mount(path()); var server=new RuntimeServer(fs,UUID.randomUUID())) {
                server.publish();
                var s=session(server,"root");
                try {
                    if(rootAccessible) {
                        server.execute(s,SWITCH_IDENTITY,credentials("alice"));
                        assertEquals(home,s.home); assertEquals(0,s.cwd);
                        assertThrows(SecurityException.class,()->fs.list(s.actor,s.cwd,"/"));
                        assertThrows(SecurityException.class,()->fs.directory(s.actor,home,"."));
                        assertEquals(0,fs.directory(s.actor,home,"/"));
                    } else {
                        var actor=s.actor;
                        assertEquals(ACCESS_DENIED,assertThrows(RuntimeClient.Failure.class,
                                ()->server.execute(s,SWITCH_IDENTITY,credentials("alice"))).code);
                        assertSame(actor,s.actor); assertEquals(1,s.home); assertEquals(1,s.cwd);
                    }
                } finally { server.disconnect(s); }
            }
        }
    }

    /**
     * Comprueba el cierre por fallo y la desconexión durante una transacción.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void disconnectDuringTransactionAndTypedFaultShutdown() throws Exception {
        try(var ignored=create()) {}
        for(boolean fault:new boolean[]{false,true}) {
            var attempted=new CountDownLatch(1); var resume=new CountDownLatch(1);
            var injected=new IOException("test commit");
            try(var fs=OperationalFileSystem.mount(path(),step->{
                if(step==IndexedStorage.Step.WRITE) {
                    attempted.countDown();
                    try { if(!resume.await(5,TimeUnit.SECONDS)) throw new IOException("Test deadline"); }
                    catch(InterruptedException e) { throw new IOException(e); }
                }
                if(fault && step==IndexedStorage.Step.FLUSH) throw injected;
                if(fault && step==IndexedStorage.Step.RESTORE_FLUSH) throw new IOException("test rollback");
            }); var server=new RuntimeServer(fs,UUID.randomUUID()); var pool=Executors.newVirtualThreadPerTaskExecutor()) {
                server.publish();
                var caller=session(server,"root");
                try {
                    var changing=pool.submit(()->server.coordinate(caller,()->
                            fs.create(caller.actor,0,fault?"/fault":"/committed",Fcb.Type.FILE)));
                    assertTrue(attempted.await(5,TimeUnit.SECONDS));
                    caller.socket.close(); // Perder el transporte no cancela el trabajo de almacenamiento.
                    var disconnected=pool.submit(()->server.disconnect(caller));
                    resume.countDown();
                    if(fault) {
                        assertSame(injected,assertThrows(ExecutionException.class,()->changing.get(5,TimeUnit.SECONDS)).getCause());
                        assertTrue(fs.faulted());
                        assertTrue(injected.getSuppressed().length > 0);
                        var rejected = assertThrows(RuntimeClient.Failure.class,
                                () -> server.execute(caller,GET_SESSION,ByteBuffer.allocate(0)));
                        assertEquals(STORAGE_FAULTED,rejected.code);
                        assertEquals(0,rejected.outcome);
                        var frame = new Frame(GET_SESSION,9,EMPTY);
                        var closedTransport = new OutputStream() {
                            /**
                             * Inyecta la escritura controlada por el escenario.
                             *
                             * @param value valor que se incorpora
                             */
                            public void write(int value) { fail("Write after fault shutdown"); }
                        };
                        assertFalse(server.respond(caller,frame,closedTransport));
                        assertEquals(RuntimeServer.Life.FAULTED,server.snapshot().lifecycle());
                        try(var socket=new Socket()) { assertNull(server.admit(socket)); }
                    } else assertEquals(Fcb.Type.FILE,changing.get(5,TimeUnit.SECONDS).type());
                    disconnected.get(5,TimeUnit.SECONDS);
                } finally { resume.countDown(); server.disconnect(caller); }
            }
            try(var fs=OperationalFileSystem.mount(path())) {
                assertEquals(1,fs.list(fs.authenticate("root",pass),0,"/").stream().filter(e->e.name().equals("committed")).count());
            }
        }
    }

    // FS-F08 — Operaciones sobre recursos.

    /**
     * Codifica la ruta con el flag solicitado.
     *
     * @param flags bits de opciones de la solicitud
     * @param path ruta virtual del recurso
     * @return bytes de la ruta con el flag solicitado
     * @throws IOException si falla la operación de entrada o salida
     */
    static byte[] flagged(int flags,String path) throws IOException {
        var b=ByteBuffer.allocate(4099);
        b.put((byte)flags);
        putText(b,CharBuffer.wrap(path),MAX_PATH);
        return used(b);
    }
    /**
     * Codifica las rutas para la solicitud.
     *
     * @param values valores del escenario
     * @return bytes de las rutas para la solicitud
     * @throws IOException si falla la operación de entrada o salida
     */
    static byte[] paths(String... values) throws IOException {
        var b=ByteBuffer.allocate(2+values.length*4098);
        b.putShort((short)values.length);
        for(String value:values) putText(b,CharBuffer.wrap(value),MAX_PATH);
        return used(b);
    }
    /**
     * Obtiene los bytes de la solicitud preparada.
     *
     * @param b buffer de datos binarios
     * @return payload de la solicitud
     */
    static byte[] bytes(ByteBuffer b) { return Arrays.copyOfRange(b.array(),0,b.limit()); }

    /**
     * Obtiene el payload de la respuesta esperada. Envía la solicitud por la ruta real de respuesta y
     * obtiene el frame resultante.
     *
     * @param server RuntimeServer que atiende la solicitud de prueba
     * @param s Session de la conexión
     * @param type tipo que selecciona la operación
     * @param payload bytes del cuerpo del frame
     * @return frame validado
     * @throws IOException si falla la operación de entrada o salida
     */
    static Frame reply(RuntimeServer server,RuntimeServer.Session s,int type,byte[] payload) throws IOException {
        var out=new ByteArrayOutputStream();
        server.respond(s,new Frame(type,1,payload),out);
        return read(new ByteArrayInputStream(out.toByteArray()),0,1,t->true);
    }
    /**
     * Extrae el código de rechazo.
     *
     * @param server RuntimeServer que atiende la solicitud de prueba
     * @param s Session de la conexión
     * @param type tipo que selecciona la operación
     * @param payload bytes del cuerpo del frame
     * @return el código de rechazo
     * @throws IOException si falla la operación de entrada o salida
     */
    static int errorCode(RuntimeServer server,RuntimeServer.Session s,int type,byte[] payload) throws IOException {
        try(var f=reply(server,s,type,payload)) {
            if(f.type()!=ERROR) return 0;
            var b=f.payload();
            int code=Short.toUnsignedInt(b.getShort());
            assertEquals(0,b.get()); // Todo rechazo FS-F08 precede a la primera escritura.
            return code;
        }
    }

    /**
     * Comprueba rechazos de operaciones y protecciones entre Sessions.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void resourceOperationsMapRejectionsAndRespectOtherSessions() throws Exception {
        try(var fs=create()) {
            var root=fs.authenticate("root",pass);
            fs.makeDirectories(root,0,List.of("/shared","/shared/sub"));
            fs.create(root,0,"/shared/file",Fcb.Type.FILE);
        }
        try(var fs=OperationalFileSystem.mount(path()); var server=new RuntimeServer(fs,UUID.randomUUID())) {
            server.publish();
            var a=session(server,"root");
            var b=session(server,"root");
            try {
                assertEquals(0,errorCode(server,a,SET_CWD,bytes(texts("/"))));
                assertEquals(0,errorCode(server,b,SET_CWD,bytes(texts("/shared/sub"))));
                var handle=server.acquire(a,"/shared/file",false);
                assertEquals(FILE_IN_USE,errorCode(server,a,REMOVE,flagged(0,"/shared/file")));
                assertEquals(FILE_IN_USE,errorCode(server,a,REMOVE,flagged(1,"/shared")));
                server.release(a,handle.id());
                assertEquals(CWD_IN_USE,errorCode(server,a,REMOVE,flagged(1,"/shared")));
                assertEquals(CWD_IN_USE,errorCode(server,a,REMOVE,flagged(0,"/shared/sub")));
                assertEquals(NOT_EMPTY,errorCode(server,a,REMOVE,flagged(0,"/shared")));
                assertEquals(PROTECTED,errorCode(server,a,REMOVE,flagged(1,"/user")));
                assertEquals(NOT_FOUND,errorCode(server,a,REMOVE,flagged(0,"/missing")));
                assertEquals(NOT_FOUND,errorCode(server,a,REMOVE,flagged(0,"/*.none")));
                assertEquals(ALREADY_EXISTS,errorCode(server,a,MKDIR,paths("/new","/shared")));
                assertEquals(ALREADY_EXISTS,errorCode(server,a,TOUCH,bytes(texts("/shared/file"))));
                assertEquals(INVALID_REQUEST,errorCode(server,a,MOVE,bytes(texts("/shared","/shared/sub/x"))));
                assertEquals(NOT_FOUND,errorCode(server,a,LIST,flagged(0,"/new")));

                // Un movimiento conserva el FCB del CWD de la otra Session con su nueva ruta.
                assertEquals(0,errorCode(server,a,MOVE,bytes(texts("/shared/sub","/moved"))));
                var profile=ByteBuffer.wrap(server.execute(b,GET_PROFILE,ByteBuffer.allocate(0)));
                for(int i=0;i<2;i++) text(profile,MAX_FULL_NAME);
                profile.getInt();
                text(profile,MAX_NAME); text(profile,MAX_VOLUME);
                assertEquals("/moved",text(profile,MAX_PATH));

                assertEquals(0,errorCode(server,a,MKDIR,paths("/x","/x/y")));
                try(var listing=reply(server,a,LIST,flagged(1,"/x"))) {
                    assertEquals(LISTING,listing.type());
                    assertEquals(1,listing.payload().getInt());
                }
                try(var matches=reply(server,a,WHEREIS,bytes(texts("y","/")))) {
                    assertEquals(MATCHES,matches.type());
                    var m=matches.payload();
                    assertEquals(0,m.get());
                    assertEquals(0,m.getInt());
                    assertEquals(1,m.getInt());
                    assertEquals("/x/y",text(m,MAX_PATH));
                    end(m);
                }
                assertEquals(0,errorCode(server,a,REMOVE,flagged(1,"/x")));
                assertThrows(Protocol.class,()->server.execute(a,LIST,ByteBuffer.wrap(flagged(2,"/"))));
            } finally { server.disconnect(a); server.disconnect(b); }
        }
    }

    // FS-F09 — Links y permisos.

    /**
     * Codifica el nombre y la ruta para la solicitud.
     *
     * @param flags bits de opciones de la solicitud
     * @param name nombre exacto que se procesa
     * @param path ruta virtual del recurso
     * @return bytes del nombre y la ruta para la solicitud
     * @throws IOException si falla la operación de entrada o salida
     */
    static byte[] named(int flags,String name,String path) throws IOException {
        var b=ByteBuffer.allocate(1+34+4098);
        b.put((byte)flags);
        putText(b,CharBuffer.wrap(name),MAX_NAME);
        putText(b,CharBuffer.wrap(path),MAX_PATH);
        return used(b);
    }
    /**
     * Codifica el modo y la ruta para la solicitud.
     *
     * @param mode máscara de permisos de propietario y grupo
     * @param path ruta virtual del recurso
     * @return bytes del modo y la ruta para la solicitud
     * @throws IOException si falla la operación de entrada o salida
     */
    static byte[] moded(int mode,String path) throws IOException {
        var b=ByteBuffer.allocate(1+4098);
        b.put((byte)mode);
        putText(b,CharBuffer.wrap(path),MAX_PATH);
        return used(b);
    }

    /**
     * Verifica la correspondencia entre rechazos de links y permisos y sus respuestas.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void linkAndPermissionOperationsMapRejections() throws Exception {
        try(var fs=create()) {
            fs.create(fs.authenticate("root",pass),0,"/f",Fcb.Type.FILE);
        }
        try(var fs=OperationalFileSystem.mount(path()); var server=new RuntimeServer(fs,UUID.randomUUID())) {
            server.publish();
            var a=session(server,"root");
            try {
                // Aquí el destino relativo se resuelve desde el directorio raíz donde reside el link.
                assertEquals(0,errorCode(server,a,LINK,bytes(texts("f","/a"))));
                assertEquals(0,errorCode(server,a,LINK,bytes(texts("/a","/b"))));
                assertEquals(ALREADY_EXISTS,errorCode(server,a,LINK,bytes(texts("/f","/a"))));
                assertEquals(INVALID_TYPE,errorCode(server,a,LINK,bytes(texts("/user","/c"))));
                assertEquals(NOT_FOUND,errorCode(server,a,LINK,bytes(texts("/missing","/c"))));

                // chmod sigue la cadena hasta /f. chown y chgrp operan sobre el link.
                assertEquals(0,errorCode(server,a,CHMOD,moded(064,"/b")));
                assertEquals(064,fs.listing(a.actor,0,"/f",false).getFirst().fcb().mode());
                // Los recursos de root comienzan con GID 0.
                assertEquals(0,errorCode(server,a,CHGRP,named(0,"users","/b")));
                assertEquals(1,fs.listing(a.actor,0,"/b",false).getFirst().fcb().group());
                assertEquals(0,fs.listing(a.actor,0,"/f",false).getFirst().fcb().group());
                assertEquals(PROTECTED,errorCode(server,a,CHOWN,named(1,"root","/user")));
                assertEquals(PROTECTED,errorCode(server,a,CHGRP,named(0,"users","/root")));
                assertEquals(NOT_FOUND,errorCode(server,a,CHGRP,named(0,"nobody","/f")));
                assertEquals(NOT_FOUND,errorCode(server,a,CHOWN,named(0,"nobody","/f")));

                assertEquals(0,errorCode(server,a,REMOVE,flagged(0,"/f")));
                assertEquals(DANGLING_LINK,errorCode(server,a,CHMOD,moded(060,"/b")));
                // Al ocupar /b el nombre /f, la cadena /a → /f → /a forma un ciclo.
                assertEquals(0,errorCode(server,a,MOVE,bytes(texts("/b","/f"))));
                assertEquals(LINK_LOOP,errorCode(server,a,CHMOD,moded(060,"/a")));
                try(var listing=reply(server,a,LIST,flagged(0,"/a"))) {
                    var b=listing.payload();
                    assertEquals(1,b.getInt());
                    b.position(b.position()+6); // Profundidad, flags, tipo y modo.
                    text(b,MAX_NAME); text(b,MAX_NAME);
                    b.position(b.position()+16);
                    assertEquals("/a",text(b,MAX_PATH));
                    assertEquals("f",text(b,MAX_PATH));
                }
                assertThrows(Protocol.class,()->server.execute(a,CHMOD,ByteBuffer.wrap(moded(64,"/a"))));
                assertThrows(Protocol.class,()->server.execute(a,CHOWN,ByteBuffer.wrap(named(2,"root","/a"))));
            } finally { server.disconnect(a); }
        }
    }

    // FS-F10 — Acceso a archivos.

    /**
     * Extrae el handle abierto de la respuesta.
     *
     * @param server RuntimeServer que atiende la solicitud de prueba
     * @param s Session de la conexión
     * @param path ruta virtual del recurso
     * @return identificador de la instancia o handle solicitado
     * @throws IOException si falla la operación de entrada o salida
     */
    UUID opened(RuntimeServer server,RuntimeServer.Session s,String path) throws IOException {
        return uuid(ByteBuffer.wrap(server.execute(s,OPEN_READ,texts(path))));
    }
    /**
     * Construye la solicitud de lectura por rango.
     *
     * @param handle identificador del handle de la Session
     * @param offset desplazamiento inicial en bytes
     * @param length longitud solicitada
     * @return bytes de la solicitud de lectura por rango
     */
    static byte[] rangeRequest(UUID handle,long offset,int length) {
        var b=ByteBuffer.allocate(28);
        uuid(b,handle);
        return b.putLong(offset).putInt(length).array();
    }
    /**
     * Obtiene los datos del rango solicitado.
     *
     * @param server RuntimeServer que atiende la solicitud de prueba
     * @param s Session de la conexión
     * @param handle identificador del handle de la Session
     * @param offset desplazamiento inicial en bytes
     * @param length longitud solicitada
     * @return bytes de los datos del rango solicitado
     * @throws IOException si falla la operación de entrada o salida
     */
    static byte[] range(RuntimeServer server,RuntimeServer.Session s,UUID handle,long offset,int length) throws IOException {
        return server.execute(s,READ_RANGE,ByteBuffer.wrap(rangeRequest(handle,offset,length)));
    }
    /**
     * Codifica el identificador del handle.
     *
     * @param handle identificador del handle de la Session
     * @return bytes del identificador del handle
     */
    static byte[] handleBytes(UUID handle) {
        var b=ByteBuffer.allocate(16);
        uuid(b,handle);
        return b.array();
    }

    /**
     * Comprueba lectores compartidos, revalidación y liberación.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void readHandlesAreSharedRevalidatedAndReleased() throws Exception {
        // A 512 B, más de 124 referencias requieren dos index blocks.
        byte[] content=new byte[70000];
        for(int i=0;i<content.length;i++) content[i]=(byte)(i*31);
        try(var fs=create()) {
            var root=fs.authenticate("root",pass);
            int home=fs.createUser(root,"alice","Alice",null,pass,pass).home();
            fs.createUser(root,"bob","Bob",null,pass,pass);
            var alice=fs.authenticate("alice",pass);
            fs.create(alice,home,"big",Fcb.Type.FILE);
            fs.write(alice,home,"big",content);
            fs.makeDirectories(alice,home,List.of("dir"));
            fs.changeMode(alice,home,075,".");
            fs.changeMode(alice,home,064,"big");
        }
        try(var fs=OperationalFileSystem.mount(path()); var server=new RuntimeServer(fs,UUID.randomUUID())) {
            server.publish();
            var a=session(server,"alice");
            var b=session(server,"bob");
            var r=session(server,"root");
            var n=session(server,"bob");
            try {
                UUID ha=opened(server,a,"big");
                assertEquals(RuntimeServer.State.READER,a.state);
                assertThrows(Protocol.class,()->server.execute(a,LIST,ByteBuffer.wrap(flagged(0,"."))));
                UUID hb=opened(server,b,"/user/alice/big");
                assertEquals(2,server.snapshot().handles());
                assertEquals(1,server.snapshot().distinctFiles());
                assertEquals(FILE_IN_USE,assertThrows(RuntimeClient.Failure.class,
                        ()->server.acquire(r,"/user/alice/big",true)).code);
                assertEquals(FILE_IN_USE,errorCode(server,r,REMOVE,flagged(0,"/user/alice/big")));

                var read=new ByteArrayOutputStream();
                long offset=0;
                boolean last=false;
                while(!last) {
                    byte[] chunk=range(server,a,ha,offset,MAX_READ);
                    read.write(chunk);
                    offset+=chunk.length;
                    last=chunk.length<MAX_READ;
                }
                assertArrayEquals(content,read.toByteArray());
                assertEquals(0,range(server,a,ha,content.length,10).length);
                assertEquals(INVALID_REQUEST,errorCode(server,a,READ_RANGE,rangeRequest(ha,content.length+1,10)));
                assertThrows(Protocol.class,()->range(server,a,ha,0,MAX_READ+1));
                assertEquals(ACCESS_DENIED,errorCode(server,a,READ_RANGE,rangeRequest(hb,0,1)));

                // El handle vinculado al FCB permite continuar leyendo después de mover el archivo.
                assertEquals(0,errorCode(server,r,MOVE,bytes(texts("/user/alice/big","/user/alice/moved"))));
                assertArrayEquals(Arrays.copyOf(content,3),range(server,b,hb,0,3));

                // Dos lectores del mismo archivo cuentan como un archivo abierto para cualquier usuario.
                assertEquals(1,RuntimeClient.decodeOpenFiles(server.execute(r,FILES_OPEN,ByteBuffer.allocate(0))));
                assertEquals(1,RuntimeClient.decodeOpenFiles(server.execute(n,FILES_OPEN,ByteBuffer.allocate(0))));

                // Revocar el permiso impide leer más bytes pero permite cerrar el handle.
                fs.changeMode(r.actor,0,060,"/user/alice/moved");
                assertEquals(ACCESS_DENIED,errorCode(server,b,READ_RANGE,rangeRequest(hb,0,1)));
                assertArrayEquals(Arrays.copyOf(content,1),range(server,a,ha,0,1));
                assertEquals(0,errorCode(server,b,CLOSE,handleBytes(hb)));
                assertEquals(RuntimeServer.State.COMMAND,b.state);
                assertThrows(Protocol.class,()->server.execute(b,CLOSE,ByteBuffer.wrap(handleBytes(hb))));
                assertEquals(ACCESS_DENIED,errorCode(server,a,CLOSE,handleBytes(UUID.randomUUID())));

                // La validación de tipo precede a la de permisos.
                assertEquals(INVALID_TYPE,errorCode(server,n,OPEN_READ,bytes(texts("/user/alice/dir"))));
                assertEquals(NOT_FOUND,errorCode(server,n,OPEN_READ,bytes(texts("/user/alice/none"))));
                assertEquals(ACCESS_DENIED,errorCode(server,n,OPEN_READ,bytes(texts("/user/alice/moved"))));
                assertEquals(RuntimeServer.State.COMMAND,n.state);

                // La desconexión libera el handle del lector.
                server.disconnect(a);
                assertEquals(0,server.snapshot().handles());
                assertEquals(0,errorCode(server,r,REMOVE,flagged(0,"/user/alice/moved")));
            } finally {
                server.disconnect(a);
                server.disconnect(b);
                server.disconnect(r);
                server.disconnect(n);
            }
        }
    }

    // FS-F11 — Editor.

    /**
     * Codifica el contenido para guardarlo con el handle.
     *
     * @param handle identificador del handle de la Session
     * @param content contenido del recurso en bytes
     * @return bytes del contenido para guardarlo con el handle
     */
    static byte[] saveRequest(UUID handle,byte[] content) {
        var b=ByteBuffer.allocate(16+content.length);
        uuid(b,handle);
        return b.put(content).array();
    }
    /**
     * Codifica el texto del escenario en UTF-8.
     *
     * @param text texto que se procesa
     * @return bytes del texto del escenario en UTF-8
     */
    static byte[] utf8(String text) { return text.getBytes(java.nio.charset.StandardCharsets.UTF_8); }

    /**
     * Verifica exclusión del editor, vinculación al FCB y conservación tras rechazo.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void editorHandleIsExclusiveSavesTheBoundFileAndKeepsItOnRefusal() throws Exception {
        try(var fs=create()) {
            var root=fs.authenticate("root",pass);
            int home=fs.createUser(root,"alice","Alice",null,pass,pass).home();
            fs.createUser(root,"bob","Bob",null,pass,pass);
            var alice=fs.authenticate("alice",pass);
            fs.create(alice,home,"note.txt",Fcb.Type.FILE);
            fs.create(alice,home,"other",Fcb.Type.FILE);
            fs.makeDirectories(alice,home,List.of("dir"));
            fs.link(alice,home,"note.txt","ln");
            fs.changeMode(alice,home,075,".");
        }
        try(var fs=OperationalFileSystem.mount(path()); var server=new RuntimeServer(fs,UUID.randomUUID())) {
            server.publish();
            var a=session(server,"alice");
            var a2=session(server,"alice");
            var r=session(server,"root");
            var b=session(server,"bob");
            try {
                // note sigue el link final y adquiere el WRITE handle exclusivo.
                UUID he=uuid(ByteBuffer.wrap(server.execute(a,OPEN_EDIT,texts("ln"))));
                assertEquals(RuntimeServer.State.EDITOR,a.state);
                assertEquals(FILE_IN_USE,errorCode(server,a2,OPEN_READ,bytes(texts("note.txt"))));
                assertEquals(FILE_IN_USE,errorCode(server,a2,OPEN_EDIT,bytes(texts("/user/alice/note.txt"))));
                assertThrows(Protocol.class,()->server.execute(a,LIST,ByteBuffer.wrap(flagged(0,"."))));

                assertEquals(0,errorCode(server,a,SAVE,saveRequest(he,utf8("hola\n"))));
                assertArrayEquals(utf8("hola\n"),range(server,a,he,0,MAX_READ));

                // Mover el archivo o cambiar el link conserva el FCB original como destino del guardado.
                assertEquals(0,errorCode(server,r,MOVE,bytes(texts("/user/alice/note.txt","/user/alice/moved.txt"))));
                assertEquals(0,errorCode(server,r,REMOVE,flagged(0,"/user/alice/ln")));
                assertEquals(0,errorCode(server,r,LINK,bytes(texts("other","/user/alice/ln"))));
                assertEquals(0,errorCode(server,a,SAVE,saveRequest(he,utf8("dos ñ"))));
                assertArrayEquals(utf8("dos ñ"),range(server,a,he,0,MAX_READ));

                // Un guardado rechazado conserva el contenido y el handle del editor.
                assertEquals(NO_SPACE,errorCode(server,a,SAVE,saveRequest(he,new byte[MAX_EDIT])));
                fs.changeMode(r.actor,0,040,"/user/alice/moved.txt");
                assertEquals(ACCESS_DENIED,errorCode(server,a,SAVE,saveRequest(he,utf8("x"))));
                assertEquals(RuntimeServer.State.EDITOR,a.state);
                assertEquals(1,server.snapshot().handles());
                assertArrayEquals(utf8("dos ñ"),range(server,a,he,0,MAX_READ));
                fs.changeMode(r.actor,0,064,"/user/alice/moved.txt");
                assertThrows(Protocol.class,()->errorCode(server,a2,SAVE,saveRequest(he,utf8("x"))),
                        "a session outside EDITOR cannot save");

                assertEquals(0,errorCode(server,a,CLOSE,handleBytes(he)));
                assertEquals(RuntimeServer.State.COMMAND,a.state);
                UUID hr=opened(server,a2,"moved.txt");
                assertArrayEquals(utf8("dos ñ"),range(server,a2,hr,0,MAX_READ));
                assertThrows(Protocol.class,()->server.execute(a2,SAVE,ByteBuffer.wrap(saveRequest(hr,utf8("x")))));
                assertEquals(0,errorCode(server,a2,CLOSE,handleBytes(hr)));
                UUID untouched=opened(server,r,"/user/alice/other");
                assertEquals(0,range(server,r,untouched,0,MAX_READ).length);
                assertEquals(0,errorCode(server,r,CLOSE,handleBytes(untouched)));

                // Editar exige r+w y un archivo existente.
                assertEquals(ACCESS_DENIED,errorCode(server,b,OPEN_EDIT,bytes(texts("/user/alice/moved.txt"))));
                assertEquals(NOT_FOUND,errorCode(server,a2,OPEN_EDIT,bytes(texts("none"))));
                assertEquals(INVALID_TYPE,errorCode(server,a2,OPEN_EDIT,bytes(texts("dir"))));
                assertEquals(RuntimeServer.State.COMMAND,a2.state);

                // Al desconectar se libera el handle. Las ediciones locales pendientes nunca llegaron al servidor.
                uuid(ByteBuffer.wrap(server.execute(a2,OPEN_EDIT,texts("moved.txt"))));
                assertEquals(1,server.snapshot().handles());
                server.disconnect(a2);
                assertEquals(0,server.snapshot().handles());
            } finally {
                server.disconnect(a);
                server.disconnect(a2);
                server.disconnect(r);
                server.disconnect(b);
            }
        }
        RuntimeWire.size(SAVE,16+MAX_EDIT);
        assertThrows(Protocol.class,()->RuntimeWire.size(SAVE,16+MAX_EDIT+1));
        assertThrows(Protocol.class,()->RuntimeWire.size(SAVE,15));
    }

    /**
     * Contrasta la Open File Table con golden bytes y límites.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void openFilesGoldenBytesAndBounds() throws Exception {
        byte[] expected=HexFormat.of().parseHex("00000005");
        assertArrayEquals(expected,RuntimeServer.encodeOpenFiles(5));
        assertEquals(5,RuntimeClient.decodeOpenFiles(expected));
        assertThrows(Protocol.class,()->RuntimeClient.decodeOpenFiles(HexFormat.of().parseHex("ffffffff")));
        assertThrows(Protocol.class,()->RuntimeClient.decodeOpenFiles(HexFormat.of().parseHex("0000000100")));
        assertThrows(Protocol.class,()->RuntimeWire.size(OPEN_FILES,12));
        assertThrows(Protocol.class,()->RuntimeWire.size(DATA,MAX_READ+1));
        assertThrows(Protocol.class,()->RuntimeWire.size(READ_RANGE,27));
    }

    /**
     * Contrasta la fila de listado con golden bytes independientes.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void listingRecordGoldenBytes() throws Exception {
        var fcb=new Fcb(Fcb.Type.FILE,060,5,1,1,3,-1,0,0,7);
        var item=new OperationalFileSystem.Listed(1,"a",fcb,"u","users",false,"");
        var linkFcb=new Fcb(Fcb.Type.SYMBOLIC_LINK,077,6,1,1,3,9,1,0,7);
        var link=new OperationalFileSystem.Listed(0,"l",linkFcb,"u","users",false,"f");
        byte[] expected=HexFormat.of().parseHex(
                "00000002"
                +"0001"+"00"+"01"+"0030"+"000175"+"00057573657273"
                +"0000000000000000"+"0000000000000007"+"000161"+"0000"
                +"0000"+"00"+"03"+"003f"+"000175"+"00057573657273"
                +"0000000000000001"+"0000000000000007"+"00016c"+"000166");
        assertArrayEquals(expected,RuntimeServer.encodeListing(List.of(item,link)));
    }

    // FS-F12 — Visualización.

    /**
     * Decodifica el informe obtenido del servidor.
     *
     * @param server RuntimeServer que atiende la solicitud de prueba
     * @param s Session de la conexión
     * @param type tipo que selecciona la operación
     * @param payload bytes del cuerpo del frame
     * @return informe con sus campos ordenados
     * @throws IOException si falla la operación de entrada o salida
     */
    static Report report(RuntimeServer server,RuntimeServer.Session s,int type,byte[] payload) throws IOException {
        try(var f=reply(server,s,type,payload)) {
            assertEquals(REPORT,f.type());
            return Report.decode(f.data());
        }
    }
    /**
     * Localiza el valor del campo del informe.
     *
     * @param report informe estructurado
     * @param name nombre exacto que se procesa
     * @return el valor del campo del informe
     */
    static String value(Report report,String name) {
        for(var field:report.fields()) {
            if(field.name().equals(name)) return field.value();
        }
        throw new AssertionError("Missing field "+name);
    }
    /**
     * Obtiene cantidad de bytes indicada al inicio de la medida. Extrae el número de bytes inicial de una medida como
     * 1048576 B (1.0 MiB).
     *
     * @param text texto que se procesa
     * @return cantidad de bytes indicada al inicio de la medida
     */
    static long bytesOf(String text) {
        return Long.parseLong(text.substring(0,text.indexOf(' ')));
    }

    /**
     * Reconcilia la asignación y los permisos publicados por infoFS y viewFCB.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void infoAndViewFcbReconcileAllocationAndPermissions() throws Exception {
        var geometry=new DiskGeometry(1<<20,512);
        try(var fs=create()) {
            var root=fs.authenticate("root",pass);
            int home=fs.createUser(root,"alice","Alice",null,pass,pass).home();
            fs.createUser(root,"bob","Bob",null,pass,pass);
            var alice=fs.authenticate("alice",pass);
            fs.create(alice,home,"a.txt",Fcb.Type.FILE);
            fs.write(alice,home,"a.txt",new byte[600]);
            fs.link(alice,home,"a.txt","ln");
            fs.changeMode(alice,home,075,".");
        }
        try(var fs=OperationalFileSystem.mount(path()); var server=new RuntimeServer(fs,UUID.randomUUID())) {
            server.publish();
            var a=session(server,"alice");
            var r=session(server,"root");
            var b=session(server,"bob");
            try {
                // Los totales autenticados coinciden con la asignación física.
                Report info=report(server,b,INFO,EMPTY);
                var names=new ArrayList<String>();
                for(var field:info.fields()) names.add(field.name());
                assertTrue(names.containsAll(List.of("Nombre del FileSystem","Tamaño","Espacio utilizado","Disponible","Bloques libres","Índices","FCB activos")));
                assertEquals(geometry.diskBytes(),bytesOf(value(info,"Tamaño")));
                long used=bytesOf(value(info,"Espacio utilizado"));
                long available=bytesOf(value(info,"Disponible"));
                assertEquals(geometry.diskBytes(),used+available);
                assertTrue(used>(long)geometry.firstAllocatable()*512);

                // viewFCB combina los campos del FCB y el estado de lectura de otra Session.
                UUID handle=opened(server,a,"a.txt");
                Report fcb=report(server,r,VIEW_FCB,bytes(texts("/user/alice/a.txt")));
                assertEquals("a.txt",value(fcb,"Nombre"));
                assertEquals("/user/alice/a.txt",value(fcb,"Ruta"));
                assertEquals("600 B",value(fcb,"Tamaño"));
                assertEquals("424",value(fcb,"Fragmentación interna"));
                assertEquals("1536",value(fcb,"Bytes asignados"));
                assertEquals("alice (UID 1)",value(fcb,"Dueño"));
                assertEquals("sí, 1 lectura(s)",value(fcb,"Abierto"));
                assertEquals(0,errorCode(server,a,CLOSE,handleBytes(handle)));
                assertEquals("no",value(report(server,r,VIEW_FCB,bytes(texts("/user/alice/a.txt"))),"Abierto"));

                // El archivo exige Read propio. El link exige Read en el padre. Bob carece de permisos de grupo sobre el archivo.
                assertEquals(ACCESS_DENIED,errorCode(server,b,VIEW_FCB,bytes(texts("/user/alice/a.txt"))));
                Report link=report(server,b,VIEW_FCB,bytes(texts("/user/alice/ln")));
                assertEquals("a.txt",value(link,"Destino"));
                assertEquals(NOT_FOUND,errorCode(server,b,VIEW_FCB,bytes(texts("/none"))));

                // El mensaje 44 ya no está definido.
                assertThrows(Protocol.class,()->server.execute(r,44,ByteBuffer.wrap(new byte[11])));
            } finally {
                server.disconnect(a);
                server.disconnect(r);
                server.disconnect(b);
            }
        }
    }

    /**
     * Codifica los argumentos de inspección.
     *
     * @param words campos textuales del escenario
     * @return bytes de los argumentos de inspección
     * @throws IOException si falla la operación de entrada o salida
     */
    private byte[] inspectArgs(String... words) throws IOException {
        var b=ByteBuffer.allocate(512).putInt(0).put((byte)words.length);
        for(String word:words) putText(b,CharBuffer.wrap(word),MAX_PATH);
        return used(b);
    }

    /**
     * Comprueba que sólo root inspecciona y que se preservan secretos e imagen.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void inspectionIsRootOnlyRedactedAndReadOnly() throws Exception {
        try(var fs=create()) {
            var actor=fs.authenticate("root",pass);
            fs.createUser(actor,"ana","Ana",null,pass,pass);
            fs.create(actor,0,"/doc",Fcb.Type.FILE);
            fs.write(actor,0,"/doc",new byte[600]);
        }
        byte[] before=Files.readAllBytes(path());
        try(var fs=OperationalFileSystem.mount(path());var server=new RuntimeServer(fs,UUID.randomUUID())) {
            server.publish();
            var root=session(server,"root"); var ordinary=session(server,"ana");
            for(String cmd:List.of("mbr","superblock","bitmap","block 3","file /doc","fcb","directories","users","groups","runtime","sessions","integrity")) {
                byte[] args=inspectArgs(cmd.split(" "));
                assertEquals(ACCESS_DENIED,errorCode(server,ordinary,INSPECT,args));
                var result=report(server,root,INSPECT,args);
                assertFalse(result.fields().isEmpty());
                if(cmd.equals("block 3")) assertTrue(value(result,"Contenido").contains("omitido"));
                if(cmd.equals("file /doc")) assertEquals("424",value(result,"Fragmentación interna"));
                if(cmd.equals("integrity")) assertEquals("OK",value(result,"D01 / D02 / D03"));
            }
            assertTrue(value(report(server,root,INSPECT,inspectArgs("block","2047")),"Contenido").contains("omitido"));
            var second=session(server,"root");
            server.acquire(root,"/doc",false); server.acquire(second,"/doc",false);
            var details=report(server,root,OFT_REPORT,new byte[4]);
            assertEquals("1",value(details,"Total de archivos abiertos"));
            assertEquals(3,details.fields().size());
            assertEquals(1,report(server,ordinary,OFT_REPORT,new byte[4]).fields().size());
            server.disconnect(root);server.disconnect(second);server.disconnect(ordinary);
        }
        assertArrayEquals(before,Files.readAllBytes(path()));
    }

    /**
     * Codifica la solicitud de página del listado.
     *
     * @param token cursor de continuación
     * @return bytes de la solicitud de página del listado
     * @throws IOException si falla la operación de entrada o salida
     */
    private byte[] listingRequest(UUID token) throws IOException {
        var b=ByteBuffer.allocate(128).put(flagged(1,"/")); uuid(b,token); return used(b);
    }

    /**
     * Comprueba el límite de página y el rechazo de cursores obsoletos.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void boundedListingAndStaleCursor() throws Exception {
        try(var fs=create();var server=new RuntimeServer(fs,UUID.randomUUID())) {
            server.publish(); var root=session(server,"root");var other=session(server,"root");
            server.listingPageBytes=80;
            var names=new ArrayList<String>();
            UUID token=Bootstrap.ZERO;
            do {
                byte[] payload=server.execute(root,LIST_PAGE,ByteBuffer.wrap(listingRequest(token)));
                assertTrue(payload.length<=80);
                var b=ByteBuffer.wrap(payload);token=uuid(b);
                assertEquals(1,b.getInt());
                b.position(b.position()+6);text(b,32);text(b,32);b.getLong();b.getLong();
                names.add(text(b,MAX_PATH));text(b,MAX_PATH);end(b);
            } while(!token.equals(Bootstrap.ZERO));
            assertEquals(List.of("root","user"),names);
            token=uuid(ByteBuffer.wrap(server.execute(root,LIST_PAGE,ByteBuffer.wrap(listingRequest(Bootstrap.ZERO)))));
            byte[] next=listingRequest(token);
            assertEquals(INVALID_REQUEST,errorCode(server,other,LIST_PAGE,next));
            server.execute(other,CHMOD,ByteBuffer.allocate(8).put((byte)070).put(texts("/user")).flip());
            assertEquals(INVALID_REQUEST,errorCode(server,root,LIST_PAGE,next));
            server.disconnect(other);server.disconnect(root);
        }
    }

    /**
     * Verifica los golden bytes y límites del informe.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void reportGoldenBytesAndBounds() throws Exception {
        var report=new Report("T",List.of(new Report.Field("a","x")));
        byte[] expected=HexFormat.of().parseHex("000154"+"01"+"000161"+"000178");
        byte[] encoded=Report.encode(report);
        assertArrayEquals(expected,encoded);
        assertEquals(report,Report.decode(encoded));
        // Se rechazan campos excesivos, campos truncados y bytes sobrantes.
        assertThrows(Protocol.class,()->Report.decode(HexFormat.of().parseHex("000154"+"21")));
        assertThrows(Protocol.class,()->Report.decode(HexFormat.of().parseHex("000154"+"01"+"000161")));
        assertThrows(Protocol.class,()->Report.decode(HexFormat.of().parseHex("000154"+"00"+"00")));
        RuntimeWire.size(INFO,0);
        assertThrows(Protocol.class,()->RuntimeWire.size(INFO,1));
        assertThrows(Protocol.class,()->RuntimeWire.size(44,10));
        assertThrows(Protocol.class,()->RuntimeWire.size(VIEW_FCB,4099));
    }
}
