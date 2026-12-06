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
    Path path() { return dir.resolve("runtime.fs"); }
    OperationalFileSystem create() throws IOException {
        return OperationalFileSystem.format(path(),new DiskGeometry(1<<20,512),"volume",pass,pass);
    }
    ByteBuffer credentials(String name) throws IOException {
        var b=ByteBuffer.allocate(548); putText(b,CharBuffer.wrap(name),32); putText(b,CharBuffer.wrap(pass),512);
        return b.flip();
    }
    RuntimeServer.Session session(RuntimeServer server,String name) throws Exception {
        var s=server.admit(new Socket());
        s.state=RuntimeServer.State.UNAUTHENTICATED;
        server.execute(s,LOGIN,credentials(name)); return s;
    }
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
    ByteBuffer texts(String... values) throws IOException {
        var b=ByteBuffer.allocate(2048);
        for(String value:values) putText(b,CharBuffer.wrap(value),512);
        return b.flip();
    }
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
                    caller.socket.close(); // Transport loss does not cancel storage work.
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

    // ---- FS-F08 resource operations ------------------------------------------------------

    static byte[] flagged(int flags,String path) throws IOException {
        var b=ByteBuffer.allocate(4099);
        b.put((byte)flags);
        putText(b,CharBuffer.wrap(path),MAX_PATH);
        return used(b);
    }
    static byte[] paths(String... values) throws IOException {
        var b=ByteBuffer.allocate(2+values.length*4098);
        b.putShort((short)values.length);
        for(String value:values) putText(b,CharBuffer.wrap(value),MAX_PATH);
        return used(b);
    }
    static byte[] bytes(ByteBuffer b) { return Arrays.copyOfRange(b.array(),0,b.limit()); }

    /** Runs one request through the real response path and returns its reply frame. */
    static Frame reply(RuntimeServer server,RuntimeServer.Session s,int type,byte[] payload) throws IOException {
        var out=new ByteArrayOutputStream();
        server.respond(s,new Frame(type,1,payload),out);
        return read(new ByteArrayInputStream(out.toByteArray()),0,1,t->true);
    }
    static int errorCode(RuntimeServer server,RuntimeServer.Session s,int type,byte[] payload) throws IOException {
        try(var f=reply(server,s,type,payload)) {
            if(f.type()!=ERROR) return 0;
            var b=f.payload();
            int code=Short.toUnsignedInt(b.getShort());
            assertEquals(0,b.get()); // every F08 rejection happens before any write
            return code;
        }
    }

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

                // Moving keeps another session's CWD on the same FCB under its new path.
                assertEquals(0,errorCode(server,a,MOVE,bytes(texts("/shared/sub","/moved"))));
                var profile=ByteBuffer.wrap(server.execute(b,GET_PROFILE,ByteBuffer.allocate(0)));
                for(int i=0;i<2;i++) text(profile,MAX_FULL_NAME);
                profile.getInt();
                text(profile,MAX_NAME); text(profile,MAX_VOLUME); text(profile,MAX_PATH);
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

    // ---- FS-F09 links and permissions ----------------------------------------------------

    static byte[] named(int flags,String name,String path) throws IOException {
        var b=ByteBuffer.allocate(1+34+4098);
        b.put((byte)flags);
        putText(b,CharBuffer.wrap(name),MAX_NAME);
        putText(b,CharBuffer.wrap(path),MAX_PATH);
        return used(b);
    }
    static byte[] moded(int mode,String path) throws IOException {
        var b=ByteBuffer.allocate(1+4098);
        b.put((byte)mode);
        putText(b,CharBuffer.wrap(path),MAX_PATH);
        return used(b);
    }

    @Test void linkAndPermissionOperationsMapRejections() throws Exception {
        try(var fs=create()) {
            fs.create(fs.authenticate("root",pass),0,"/f",Fcb.Type.FILE);
        }
        try(var fs=OperationalFileSystem.mount(path()); var server=new RuntimeServer(fs,UUID.randomUUID())) {
            server.publish();
            var a=session(server,"root");
            try {
                // A relative target starts at the link's directory, here "/".
                assertEquals(0,errorCode(server,a,LINK,bytes(texts("f","/a"))));
                assertEquals(0,errorCode(server,a,LINK,bytes(texts("/a","/b"))));
                assertEquals(ALREADY_EXISTS,errorCode(server,a,LINK,bytes(texts("/f","/a"))));
                assertEquals(INVALID_TYPE,errorCode(server,a,LINK,bytes(texts("/user","/c"))));
                assertEquals(NOT_FOUND,errorCode(server,a,LINK,bytes(texts("/missing","/c"))));

                // chmod follows the whole chain to /f; chown and chgrp act on the link itself.
                assertEquals(0,errorCode(server,a,CHMOD,moded(064,"/b")));
                assertEquals(064,fs.listing(a.actor,0,"/f",false).getFirst().fcb().mode());
                // Root's resources start in group root (0).
                assertEquals(0,errorCode(server,a,CHGRP,named(0,"users","/b")));
                assertEquals(1,fs.listing(a.actor,0,"/b",false).getFirst().fcb().group());
                assertEquals(0,fs.listing(a.actor,0,"/f",false).getFirst().fcb().group());
                assertEquals(PROTECTED,errorCode(server,a,CHOWN,named(1,"root","/user")));
                assertEquals(PROTECTED,errorCode(server,a,CHGRP,named(0,"users","/root")));
                assertEquals(NOT_FOUND,errorCode(server,a,CHGRP,named(0,"nobody","/f")));
                assertEquals(NOT_FOUND,errorCode(server,a,CHOWN,named(0,"nobody","/f")));

                assertEquals(0,errorCode(server,a,REMOVE,flagged(0,"/f")));
                assertEquals(DANGLING_LINK,errorCode(server,a,CHMOD,moded(060,"/b")));
                // /b now takes the name /f, so /a -> /f -> /a is a loop.
                assertEquals(0,errorCode(server,a,MOVE,bytes(texts("/b","/f"))));
                assertEquals(LINK_LOOP,errorCode(server,a,CHMOD,moded(060,"/a")));
                try(var listing=reply(server,a,LIST,flagged(0,"/a"))) {
                    var b=listing.payload();
                    assertEquals(1,b.getInt());
                    b.position(b.position()+6); // depth, flags, type, mode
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

    // ---- FS-F10 file access --------------------------------------------------------------

    UUID opened(RuntimeServer server,RuntimeServer.Session s,String path) throws IOException {
        return uuid(ByteBuffer.wrap(server.execute(s,OPEN_READ,texts(path))));
    }
    static byte[] rangeRequest(UUID handle,long offset,int length) {
        var b=ByteBuffer.allocate(28);
        uuid(b,handle);
        return b.putLong(offset).putInt(length).array();
    }
    static byte[] range(RuntimeServer server,RuntimeServer.Session s,UUID handle,long offset,int length) throws IOException {
        return server.execute(s,READ_RANGE,ByteBuffer.wrap(rangeRequest(handle,offset,length)));
    }
    static byte[] handleBytes(UUID handle) {
        var b=ByteBuffer.allocate(16);
        uuid(b,handle);
        return b.array();
    }

    @Test void readHandlesAreSharedRevalidatedAndReleased() throws Exception {
        // Larger than one index block's 124 data references at 512 B, so the chain has two index blocks.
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

                // The handle binds the FCB, so a move does not interrupt the reader.
                assertEquals(0,errorCode(server,r,MOVE,bytes(texts("/user/alice/big","/user/alice/moved"))));
                assertArrayEquals(Arrays.copyOf(content,3),range(server,b,hb,0,3));

                var rootView=RuntimeClient.decodeOpenFiles(server.execute(r,FILES_OPEN,ByteBuffer.allocate(0)));
                assertEquals(1,rootView.files());
                assertEquals(2,rootView.handles());
                var openers=rootView.detail().stream().map(RuntimeClient.OpenFile::username).sorted().toList();
                assertEquals(List.of("alice","bob"),openers);
                for(var item:rootView.detail()) {
                    assertEquals("/user/alice/moved",item.path());
                    assertFalse(item.write());
                }
                var bobView=RuntimeClient.decodeOpenFiles(server.execute(n,FILES_OPEN,ByteBuffer.allocate(0)));
                assertEquals(new RuntimeClient.OpenFiles(1,2,List.of()),bobView);

                // A revoked permission exposes no more bytes, but the handle can still be closed.
                fs.changeMode(r.actor,0,060,"/user/alice/moved");
                assertEquals(ACCESS_DENIED,errorCode(server,b,READ_RANGE,rangeRequest(hb,0,1)));
                assertArrayEquals(Arrays.copyOf(content,1),range(server,a,ha,0,1));
                assertEquals(0,errorCode(server,b,CLOSE,handleBytes(hb)));
                assertEquals(RuntimeServer.State.COMMAND,b.state);
                assertThrows(Protocol.class,()->server.execute(b,CLOSE,ByteBuffer.wrap(handleBytes(hb))));
                assertEquals(ACCESS_DENIED,errorCode(server,a,CLOSE,handleBytes(UUID.randomUUID())));

                // The type is checked before the permission bits.
                assertEquals(INVALID_TYPE,errorCode(server,n,OPEN_READ,bytes(texts("/user/alice/dir"))));
                assertEquals(NOT_FOUND,errorCode(server,n,OPEN_READ,bytes(texts("/user/alice/none"))));
                assertEquals(ACCESS_DENIED,errorCode(server,n,OPEN_READ,bytes(texts("/user/alice/moved"))));
                assertEquals(RuntimeServer.State.COMMAND,n.state);

                // Disconnecting releases the reader's handle.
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

    // ---- FS-F11 editor -------------------------------------------------------------------

    static byte[] saveRequest(UUID handle,byte[] content) {
        var b=ByteBuffer.allocate(16+content.length);
        uuid(b,handle);
        return b.put(content).array();
    }
    static byte[] utf8(String text) { return text.getBytes(java.nio.charset.StandardCharsets.UTF_8); }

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
                // note follows the final link and takes the exclusive WRITE handle.
                UUID he=uuid(ByteBuffer.wrap(server.execute(a,OPEN_EDIT,texts("ln"))));
                assertEquals(RuntimeServer.State.EDITOR,a.state);
                assertEquals(FILE_IN_USE,errorCode(server,a2,OPEN_READ,bytes(texts("note.txt"))));
                assertEquals(FILE_IN_USE,errorCode(server,a2,OPEN_EDIT,bytes(texts("/user/alice/note.txt"))));
                assertThrows(Protocol.class,()->server.execute(a,LIST,ByteBuffer.wrap(flagged(0,"."))));

                assertEquals(0,errorCode(server,a,SAVE,saveRequest(he,utf8("hola\n"))));
                assertArrayEquals(utf8("hola\n"),range(server,a,he,0,MAX_READ));

                // The handle binds the FCB: a move or a re-pointed link never retargets the save.
                assertEquals(0,errorCode(server,r,MOVE,bytes(texts("/user/alice/note.txt","/user/alice/moved.txt"))));
                assertEquals(0,errorCode(server,r,REMOVE,flagged(0,"/user/alice/ln")));
                assertEquals(0,errorCode(server,r,LINK,bytes(texts("other","/user/alice/ln"))));
                assertEquals(0,errorCode(server,a,SAVE,saveRequest(he,utf8("dos ñ"))));
                assertArrayEquals(utf8("dos ñ"),range(server,a,he,0,MAX_READ));

                // Refused saves change nothing and keep the editor open with its handle.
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

                // Editing needs r+w; it never creates a missing file.
                assertEquals(ACCESS_DENIED,errorCode(server,b,OPEN_EDIT,bytes(texts("/user/alice/moved.txt"))));
                assertEquals(NOT_FOUND,errorCode(server,a2,OPEN_EDIT,bytes(texts("none"))));
                assertEquals(INVALID_TYPE,errorCode(server,a2,OPEN_EDIT,bytes(texts("dir"))));
                assertEquals(RuntimeServer.State.COMMAND,a2.state);

                // Disconnecting the editor releases its handle; unsaved edits never existed on the server.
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

    @Test void openFilesGoldenBytesAndBounds() throws Exception {
        var session=new UUID(0x0102030405060708L,0x090a0b0c0d0e0f10L);
        var view=new RuntimeClient.OpenFiles(1,2,List.of(new RuntimeClient.OpenFile(session,false,"ana","/f",5)));
        byte[] expected=HexFormat.of().parseHex(
                "00000001"+"00000002"+"00000001"
                +"0102030405060708090a0b0c0d0e0f10"+"00"+"0003616e61"+"00022f66"+"0000000000000005");
        assertArrayEquals(expected,RuntimeServer.encodeOpenFiles(view));
        assertEquals(view,RuntimeClient.decodeOpenFiles(expected));
        assertThrows(Protocol.class,()->RuntimeClient.decodeOpenFiles(HexFormat.of().parseHex("000000020000000100000000")));
        assertThrows(Protocol.class,()->RuntimeWire.size(DATA,MAX_READ+1));
        assertThrows(Protocol.class,()->RuntimeWire.size(READ_RANGE,27));
    }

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

    // ---- FS-F12 visualization ------------------------------------------------------------

    static Report report(RuntimeServer server,RuntimeServer.Session s,int type,byte[] payload) throws IOException {
        try(var f=reply(server,s,type,payload)) {
            assertEquals(REPORT,f.type());
            return Report.decode(f.data());
        }
    }
    static byte[] inspectRequest(int view,int start,int count,String path) throws IOException {
        var b=ByteBuffer.allocate(9+2+MAX_PATH);
        b.put((byte)view);
        b.putInt(start);
        b.putInt(count);
        putText(b,CharBuffer.wrap(path),MAX_PATH);
        return used(b);
    }
    static Report.Section section(Report report,String titleStart) {
        for(var section:report.sections()) {
            if(section.title().startsWith(titleStart)) return section;
        }
        throw new AssertionError("Missing section "+titleStart);
    }
    /** The second cell of the row whose first cell is field. */
    static String value(Report report,String titleStart,String field) {
        for(var row:section(report,titleStart).rows()) {
            if(row.getFirst().equals(field)) return row.get(1);
        }
        throw new AssertionError("Missing field "+field);
    }

    @Test void visualizationViewsShowRealStructuresAndHideSecrets() throws Exception {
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
        // Root's salt and hash are random, so the persisted record cannot be all zero there.
        byte[] image=Files.readAllBytes(path());
        int rootCredential=geometry.userStart()*512+184;
        byte[] persistedCredential=Arrays.copyOfRange(image,rootCredential,rootCredential+48);
        assertFalse(Arrays.equals(new byte[48],persistedCredential));

        try(var fs=OperationalFileSystem.mount(path()); var server=new RuntimeServer(fs,UUID.randomUUID())) {
            server.publish();
            var a=session(server,"alice");
            var r=session(server,"root");
            var b=session(server,"bob");
            try {
                // infoFS: any user; the categories add up to the whole disk.
                Report info=report(server,b,INFO,EMPTY);
                String usedBlocks=section(info,"Espacio").rows().get(5).get(1);
                String freeBlocks=value(info,"Espacio","Libres");
                assertEquals(geometry.totalBlocks(),Integer.parseInt(usedBlocks)+Integer.parseInt(freeBlocks));
                assertEquals(String.valueOf(geometry.firstAllocatable()),
                        section(info,"Espacio").rows().getFirst().get(1));
                assertEquals("2",value(info,"Espacio","Datos de archivos"));
                assertEquals("3 de 128",value(info,"Tablas","Usuarios"));
                assertEquals(24,section(info,"Uso del disco").data().length);

                // viewFCB: real chain and open status (alice reads in another session; READER allows no views).
                UUID handle=opened(server,a,"a.txt");
                Report fcb=report(server,r,VIEW_FCB,bytes(texts("/user/alice/a.txt")));
                assertEquals("600 B",value(fcb,"Espacio","Tamaño lógico"));
                assertEquals("2",value(fcb,"Espacio","Bloques de datos"));
                assertEquals("424 B",value(fcb,"Espacio","Fragmentación interna"));
                assertEquals("sí, 1 lectura(s)",value(fcb,"FCB","Abierto"));
                assertEquals(2,section(fcb,"Cadena de índices").rows().size());
                assertEquals(0,errorCode(server,a,CLOSE,handleBytes(handle)));

                // A file needs r on itself (bob's group bits are 0); a link only r on its parent.
                assertEquals(ACCESS_DENIED,errorCode(server,b,VIEW_FCB,bytes(texts("/user/alice/a.txt"))));
                Report link=report(server,b,VIEW_FCB,bytes(texts("/user/alice/ln")));
                assertEquals("a.txt",value(link,"FCB","Destino"));
                assertEquals(NOT_FOUND,errorCode(server,b,VIEW_FCB,bytes(texts("/none"))));

                // inspectFS is root only.
                assertEquals(ACCESS_DENIED,errorCode(server,a,INSPECT,inspectRequest(Inspection.INTEGRITY,0,0,"")));
                Report integrity=report(server,r,INSPECT,inspectRequest(Inspection.INTEGRITY,0,0,""));
                for(var row:section(integrity,"Integridad").rows()) assertEquals("OK",row.get(1));

                Report mbr=report(server,r,INSPECT,inspectRequest(Inspection.MBR,0,0,""));
                byte[] sector=section(mbr,"Bytes").data();
                assertEquals(512,sector.length);
                assertEquals("OSFSIMG1",new String(sector,0,8,java.nio.charset.StandardCharsets.US_ASCII));

                // A User Table block never carries salts or hashes; a free block shows no content.
                Report users=report(server,r,INSPECT,inspectRequest(Inspection.BLOCK,geometry.userStart(),0,""));
                byte[] userPage=section(users,"Contenido").data();
                assertArrayEquals(new byte[48],Arrays.copyOfRange(userPage,184,232));
                assertEquals("root",new String(userPage,24,4,java.nio.charset.StandardCharsets.US_ASCII));
                Report free=report(server,r,INSPECT,inspectRequest(Inspection.BLOCK,geometry.totalBlocks()-1,0,""));
                assertEquals(1,free.sections().size());
                assertEquals("libre: no se muestra contenido residual",value(free,"Bloque","Contenido"));

                // The map letters come from the real owners.
                Report bitmap=report(server,r,INSPECT,inspectRequest(Inspection.BITMAP,geometry.firstAllocatable()-1,64,""));
                String letters=new String(section(bitmap,"Bitmap").data(),java.nio.charset.StandardCharsets.US_ASCII);
                assertEquals('M',letters.charAt(0));
                for(char letter:"IDFL.".toCharArray()) assertTrue(letters.indexOf(letter)>=0,"letter "+letter);
                assertEquals(-1,letters.indexOf('?'));
                assertEquals(INVALID_REQUEST,errorCode(server,r,INSPECT,inspectRequest(Inspection.BITMAP,0,0,"")));
                assertEquals(INVALID_REQUEST,errorCode(server,r,INSPECT,inspectRequest(Inspection.BITMAP,0,16385,"")));
                assertEquals(INVALID_REQUEST,errorCode(server,r,INSPECT,inspectRequest(Inspection.BLOCK,geometry.totalBlocks(),0,"")));

                // file traces entry → FCB → index → data → bitmap bits.
                Report trace=report(server,r,INSPECT,inspectRequest(Inspection.FILE,0,0,"/user/alice/a.txt"));
                assertEquals("a.txt",value(trace,"Entrada","Nombre en la entrada"));
                var bits=section(trace,"Bitmap").rows();
                assertEquals(3,bits.size());
                for(var row:bits) assertTrue(row.get(3).endsWith("1 ocupado"));

                Report tree=report(server,r,INSPECT,inspectRequest(Inspection.DIRECTORIES,0,0,"/"));
                assertEquals("/",section(tree,"Directorios").rows().getFirst().getFirst());
                assertEquals(INVALID_TYPE,errorCode(server,r,INSPECT,inspectRequest(Inspection.DIRECTORIES,0,0,"/user/alice/a.txt")));
                assertEquals(3,section(report(server,r,INSPECT,inspectRequest(Inspection.SESSIONS,0,0,"")),"Sesiones").rows().size());
                assertEquals(3,section(report(server,r,INSPECT,inspectRequest(Inspection.USERS,0,0,"")),"Usuarios").rows().size());

                // No view ever carries the discovery secret.
                String secret=HexFormat.of().formatHex(server.discovery.secret());
                Report runtime=report(server,r,INSPECT,inspectRequest(Inspection.RUNTIME,0,0,""));
                for(var row:section(runtime,"Runtime").rows()) assertFalse(row.get(1).toLowerCase().contains(secret));
                assertThrows(Protocol.class,()->server.execute(r,INSPECT,ByteBuffer.wrap(inspectRequest(13,0,0,""))));
            } finally {
                server.disconnect(a);
                server.disconnect(r);
                server.disconnect(b);
            }
        }
    }

    @Test void reportGoldenBytesAndBounds() throws Exception {
        var table=Report.table("T",List.of("a"),List.of(List.of("x")));
        var map=Report.data("M",Report.Kind.MAP,7,new byte[]{'F'});
        var report=new Report(List.of(table,map),false);
        byte[] expected=HexFormat.of().parseHex(
                "00"+"0002"
                +"000154"+"01"+"000161"+"00000001"+"000178"+"00"+"0000000000000000"+"00000000"
                +"00014d"+"00"+"00000000"+"02"+"0000000000000007"+"00000001"+"46");
        byte[] encoded=Report.encode(report);
        assertArrayEquals(expected,encoded);
        Report decoded=Report.decode(encoded);
        assertEquals(List.of(List.of("x")),decoded.sections().getFirst().rows());
        assertArrayEquals(new byte[]{'F'},decoded.sections().get(1).data());
        // A row count larger than the remaining bytes, an unknown kind or a short bar are rejected.
        assertThrows(Protocol.class,()->Report.decode(HexFormat.of().parseHex("000001"+"000154"+"01"+"000161"+"7fffffff")));
        assertThrows(Protocol.class,()->Report.decode(HexFormat.of().parseHex("000001"+"000154"+"00"+"00000000"+"09"+"0000000000000000"+"00000000")));
        assertThrows(Protocol.class,()->Report.decode(HexFormat.of().parseHex("000001"+"000154"+"00"+"00000000"+"03"+"0000000000000000"+"00000001"+"00")));
        RuntimeWire.size(INFO,0);
        assertThrows(Protocol.class,()->RuntimeWire.size(INFO,1));
        assertThrows(Protocol.class,()->RuntimeWire.size(INSPECT,10));
        assertThrows(Protocol.class,()->RuntimeWire.size(VIEW_FCB,4099));
    }
}
