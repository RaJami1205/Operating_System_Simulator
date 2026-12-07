/*
 * Conecta el cliente con la JVM propietaria por TCP loopback. Coordina discovery, arranque privado
 * y solicitudes OSIP de la Session.
 */
package io.github.rajami1205.filesystem.application;

import io.github.rajami1205.filesystem.model.disk.DiskGeometry;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import static io.github.rajami1205.filesystem.application.RuntimeWire.*;

/** Transporte del cliente. La autoridad sobre Sessions y handles permanece en el Runtime. */
public final class RuntimeClient implements AutoCloseable {
    public record Context(UUID session,int state,int uid,int home,int cwd) {}
    public static final class Failure extends IOException {
        public final int code,outcome;
        /**
         * Conserva el código y el resultado de la operación rechazada.
         *
         * @param code código de error
         * @param outcome resultado comunicado de la operación
         */
        Failure(int code,int outcome) { super("Runtime error "+code); this.code=code; this.outcome=outcome; }
        /**
         * Codifica el fallo para su respuesta por IPC.
         *
         * @return bytes del fallo para su respuesta por IPC
         */
        byte[] payload() { return error(code,outcome); }
    }
    public static final class StartupFailure extends IOException {
        public final int result;
        public final UUID disk,instance;
        /**
         * Conserva el resultado del bootstrap y los UUID recibidos.
         *
         * @param r resultado privado del bootstrap
         */
        StartupFailure(Bootstrap.Result r) {
            super(r.code()==3 ? "OUTCOME_UNKNOWN" : "Format startup result "+r.code());
            result=r.code(); disk=r.disk(); instance=r.instance();
        }
    }
    /**
     * Codifica el código de error y el resultado de la operación.
     *
     * @param code código de error
     * @param outcome resultado comunicado de la operación
     * @return bytes del código de error y el resultado de la operación
     */
    static byte[] error(int code,int outcome) {
        return ByteBuffer.allocate(3).putShort((short)code).put((byte)outcome).array();
    }
    private final Socket socket;
    private final UUID instance;
    private long last;
    /**
     * Vincula el cliente al socket y a la instancia verificada.
     *
     * @param socket conexión con el peer
     * @param d anuncio de discovery
     * @param last último identificador de frame
     */
    private RuntimeClient(Socket socket,Discovery d,long last) { this.socket=socket; instance=d.instance(); this.last=last; }
    /**
     * Obtiene la identidad de la instancia conectada.
     *
     * @return identificador de la instancia o handle solicitado
     */
    public UUID instance() { return instance; }

    /**
     * Construye el proceso Java usando el Classpath de ejecución.
     *
     * @param entry clase con el punto de entrada de la JVM
     * @param args argumentos de la llamada
     * @return configuración de la JVM hija
     */
    private static ProcessBuilder javaProcess(Class<?> entry, String... args) {
        var entries=System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator),-1);
        for(int i=0;i<entries.length;i++) entries[i]=Path.of(entries[i]).toAbsolutePath().normalize().toString();
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-cp", String.join(File.pathSeparator,entries), entry.getName()));
        command.addAll(List.of(args));
        return new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
    }
    /**
     * Inicia el proceso candidato.
     *
     * @param path ruta de la imagen en el host
     * @param format indica si se solicita formato
     * @return proceso hijo
     * @throws IOException si falla la operación de entrada o salida
     */
    static Process start(Path path,boolean format) throws IOException {
        var builder = javaProcess(RuntimeMain.class, format ? "format" : "mount", path.toString());
        if (!format) builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        return builder.start();
    }

    /**
     * El reader del pipe privado tiene vida independiente del propietario persistente. Valida
     * EOF antes de reenviar el único recibo y salir.
     */
    public static final class ReceiptReader {
        /**
         * Lee un único recibo del pipe privado y lo reenvía si es válido.
         *
         * @param args argumentos de la llamada
         */
        public static void main(String[] args) {
            try { Bootstrap.Result.read(System.in).write(System.out); }
            catch (IOException invalidOrMissing) { /* Una salida vacía indica que no se validó un recibo. */ }
        }
    }

    @FunctionalInterface
    interface FormatPipeline {
        /**
         * Inicia los procesos del pipeline privado de formato.
         *
         * @param target destino solicitado
         * @return procesos del pipeline
         * @throws IOException si falla la operación de entrada o salida
         */
        List<Process> start(Path target) throws IOException; }
    static final ScopedValue<FormatPipeline> FORMAT_PIPELINE = ScopedValue.newInstance();
    private static final int MAX_FORMAT_READERS = 32;
    private static final Set<FormatExchange> reservations = new HashSet<>();

    /**
     * Comprueba la propiedad del reader pendiente.
     *
     * @param reader reader del intercambio privado
     * @return true si el reader pertenece a un intercambio registrado
     */
    static boolean ownsReader(Process reader) {
        List<FormatExchange> snapshot;
        synchronized (reservations) { snapshot = List.copyOf(reservations); }
        for (var entry : snapshot) {
            synchronized (entry) { if (entry.reader == reader) return true; }
        }
        return false;
    }

    /**
     * Reserva capacidad antes de iniciar el reader.
     *
     * @return reserva del intercambio privado
     * @throws StartupFailure si el bootstrap no confirma el arranque
     */
    private static FormatExchange reserveReader() throws StartupFailure {
        List<FormatExchange> snapshot;
        synchronized (reservations) { snapshot = List.copyOf(reservations); }
        for (var entry : snapshot) entry.reconcile();
        synchronized (reservations) {
            if (reservations.size() >= MAX_FORMAT_READERS)
                throw new StartupFailure(new Bootstrap.Result(2,Bootstrap.ZERO,Bootstrap.ZERO));
            var exchange = new FormatExchange();
            reservations.add(exchange);
            return exchange;
        }
    }

    static final class FormatExchange {
        private boolean abandoned, sent;
        private Process reader;
        private Bootstrap.Result receipt;
        private IOException cleanupFailure;
        private final CountDownLatch workerFinished = new CountDownLatch(1);

        private IOException pending;

        /** Libera la reserva del reader. */
        private void release() {
            synchronized (reservations) { reservations.remove(this); }
        }

        /** Libera la reserva después de confirmar la salida del reader. */
        private synchronized void confirmedExit() {
            reader = null;
            release();
        }

        /** Reconcilia el estado del proceso con la reserva pendiente. */
        private void reconcile() {
            Process retained;
            synchronized (this) {
                retained = workerFinished.getCount()==0 && cleanupFailure!=null ? reader : null;
            }
            if (retained != null && !retained.isAlive()) confirmedExit();
        }

        /** Libera la reserva si el intercambio terminó sin iniciar el reader. */
        private synchronized void finishedWithoutReader() {
            if (reader == null) {
                workerFinished.countDown();
                release();
            }
        }

        /**
         * Abandona el intercambio manteniendo la propiedad de los recursos pendientes.
         *
         * @return fallo de arranque con los errores secundarios de cleanup
         */
        IOException abandon() {
            Process active;
            synchronized (this) {
                abandoned = true;
                active = reader;
            }
            boolean cleaned = true;
            if (active != null) {
                try { active.destroyForcibly(); }
                catch (RuntimeException e) { recordCleanup(e); }
                long cleanupLimit = deadline(3);
                boolean interrupted = Thread.interrupted();
                try {
                    do {
                        try {
                            workerFinished.await(Math.max(0,cleanupLimit-System.nanoTime()),TimeUnit.NANOSECONDS);
                            break;
                        } catch (InterruptedException e) { interrupted = true; }
                    } while (System.nanoTime() < cleanupLimit);
                    cleaned = workerFinished.getCount()==0;
                } finally { if (interrupted) Thread.currentThread().interrupt(); }
            }
            synchronized (this) {
                IOException failure = sent ? startupTimeout(receipt)
                        : new StartupFailure(new Bootstrap.Result(2,Bootstrap.ZERO,Bootstrap.ZERO));
                if (cleanupFailure != null) failure.addSuppressed(cleanupFailure);
                if (!cleaned || (active == null && workerFinished.getCount()!=0)) {
                    if (pending == null) pending = new IOException("Receipt reader cleanup pending");
                    failure.addSuppressed(pending);
                }
                return failure;
            }
        }

        /**
         * Registra el fallo secundario de cleanup.
         *
         * @param cause causa original
         */
        private synchronized void recordCleanup(Throwable cause) {
            if (cleanupFailure == null) {
                cleanupFailure = new IOException("Receipt reader cleanup failed", cause);
                if (pending != null) pending.addSuppressed(cleanupFailure);
            } else cleanupFailure.addSuppressed(cause);
        }

        /**
         * Intercambia la solicitud y el recibo dentro del plazo conservando la propiedad del reader.
         *
         * @param candidate estado candidato que se comprueba
         * @param receiptReader proceso que valida el recibo privado
         * @param bytes bytes de la representación binaria
         * @param limit límite de tiempo de la operación
         * @return resultado del intercambio
         * @throws IOException si falla la operación de entrada o salida
         * @throws StartupFailure si el bootstrap no confirma el arranque
         */
        Bootstrap.Result transfer(Process candidate, Process receiptReader, byte[] bytes, long limit) throws IOException {
            StartupFailure primary = null;
            synchronized (this) { reader = receiptReader; }
            try (var out = candidate.getOutputStream(); var in = receiptReader.getInputStream()) {
                synchronized (this) {
                    if (abandoned || System.nanoTime() >= limit)
                        throw new StartupFailure(new Bootstrap.Result(2,Bootstrap.ZERO,Bootstrap.ZERO));

                    // Un único OSFB acotado en un pipe inicialmente vacío ocupa menos de 1 KiB para entradas D03 válidas.
                    sent = true;
                }
                out.write(bytes);
                out.close();
                if (!receiptReader.waitFor(Math.max(0,limit-System.nanoTime()),TimeUnit.NANOSECONDS))
                    throw startupTimeout(null);
                synchronized (this) {
                    if (abandoned || System.nanoTime() >= limit) throw startupTimeout(null);
                }
                var validated = acknowledgement(in);
                synchronized (this) {
                    if (abandoned || System.nanoTime() >= limit) throw startupTimeout(null);
                    receipt = validated;
                    return receipt;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                primary = startupTimeout(null);
                throw primary;
            } catch (StartupFailure e) {
                primary = e;
                throw e;
            } catch (IOException e) {
                primary = startupTimeout(receipt);
                primary.addSuppressed(e);
                throw primary;
            } finally {
                try {
                    if (receiptReader.isAlive()) receiptReader.destroyForcibly();
                    receiptReader.onExit().orTimeout(2,TimeUnit.SECONDS).join();
                    confirmedExit();
                } catch (RuntimeException e) {
                    recordCleanup(e);
                    // Una confirmación fallida conserva la propiedad. La admisión también reconcilia salidas pendientes.
                    try { receiptReader.onExit().whenComplete((process, error) -> {
                        if (error == null) confirmedExit();
                        else recordCleanup(error);
                    }); }
                    catch (RuntimeException observationFailure) { recordCleanup(observationFailure); }
                } finally {
                    workerFinished.countDown();
                }
                synchronized (this) {
                    if (cleanupFailure != null) {
                        if (primary != null) primary.addSuppressed(cleanupFailure);
                        else {
                            var failure = startupTimeout(receipt);
                            failure.addSuppressed(cleanupFailure);
                            throw failure;
                        }
                    }
                }
            }
        }
    }
    /**
     * Adquiere el Runtime para montar la imagen.
     *
     * @param path ruta de la imagen en el host
     * @return cliente conectado al Runtime
     * @throws IOException si falla la operación de entrada o salida
     */
    public static RuntimeClient mount(Path path) throws IOException {
        return acquire(()->new Failure(RUNTIME_UNAVAILABLE,0),limit->discover(path.toRealPath(),limit,null));
    }
    /**
     * Solicita formato mediante el intercambio privado.
     *
     * @param path ruta de la imagen en el host
     * @param geometry geometría validada del disco
     * @param volume nombre del volumen
     * @param password contraseña recibida
     * @param confirmation confirmación de la nueva contraseña
     * @return cliente conectado al Runtime
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public static RuntimeClient format(Path path,DiskGeometry geometry,String volume,char[] password,char[] confirmation)
            throws IOException {
        if(password==null || confirmation==null || password.length>128 || confirmation.length>128)
            throw new IllegalArgumentException("Invalid credential");
        var input=new Bootstrap(geometry,volume,password.clone(),confirmation.clone());
        var pipeline = FORMAT_PIPELINE.orElse(target -> ProcessBuilder.startPipeline(List.of(
                javaProcess(RuntimeMain.class,"format",target.toString()), javaProcess(ReceiptReader.class))));
        FormatExchange exchange;
        try { exchange = reserveReader(); }
        catch (StartupFailure full) { input.close(); throw full; }
        try {
            return acquire(exchange::abandon,limit->{
                try(input) { return format(path,input,limit,exchange,pipeline); }
                finally { exchange.finishedWithoutReader(); }
            });
        } catch (RuntimeException | Error failure) {
            // Incluye el fallo al arrancar el worker de adquisición.
            exchange.finishedWithoutReader();
            input.close();
            throw failure;
        }
    }
    @FunctionalInterface
    interface Acquisition {
        /**
         * Ejecuta el intercambio con el proceso candidato.
         *
         * @param limit límite de tiempo de la operación
         * @return cliente conectado al Runtime
         * @throws IOException si falla la operación de entrada o salida
         */
        RuntimeClient run(long limit) throws IOException; }

    // La resolución de rutas del host y la creación de procesos pueden bloquear fuera del timeout del socket.
    /**
     * Localiza el Runtime o coordina su arranque.
     *
     * @param timeout fallo asociado al vencimiento del plazo
     * @param operation operación que se ejecuta
     * @return cliente conectado al Runtime
     * @throws IOException si falla la operación de entrada o salida
     */
    private static RuntimeClient acquire(java.util.function.Supplier<IOException> timeout,Acquisition operation) throws IOException {
        return acquire(timeout,operation,deadline(30));
    }
    /**
     * Adquiere el Runtime con el límite temporal indicado.
     *
     * @param timeout fallo asociado al vencimiento del plazo
     * @param operation operación que se ejecuta
     * @param limit límite de tiempo de la operación
     * @return cliente conectado al Runtime
     * @throws IOException si falla la operación de entrada o salida
     */
    static RuntimeClient acquire(java.util.function.Supplier<IOException> timeout, Acquisition operation, long limit)
            throws IOException {
        var completed=new CompletableFuture<RuntimeClient>();
        Thread.startVirtualThread(()->{
            try { completed.complete(operation.run(limit)); }
            catch(Throwable failure) { completed.completeExceptionally(failure); }
        });
        try { return completed.get(Math.max(0,limit-System.nanoTime()),TimeUnit.NANOSECONDS); }
        catch(ExecutionException e) {
            if(e.getCause() instanceof IOException io) throw io;
            if(e.getCause() instanceof RuntimeException invalid) throw invalid;
            if(e.getCause() instanceof Error fatal) throw fatal;
            throw new IOException(e.getCause());
        } catch(TimeoutException | InterruptedException e) {
            if(e instanceof InterruptedException) Thread.currentThread().interrupt();
            completed.thenAccept(client->RuntimeWire.close(client.socket));
            throw timeout.get();
        }
    }
    /**
     * Coordina el formato y la adquisición de la conexión.
     *
     * @param path ruta de la imagen en el host
     * @param input entrada que se suministra
     * @param limit límite de tiempo de la operación
     * @param exchange intercambio privado reservado
     * @param pipeline mecanismo de arranque de los procesos
     * @return cliente conectado al Runtime
     * @throws IOException si falla la operación de entrada o salida
     */
    private static RuntimeClient format(Path path,Bootstrap input,long limit,
            FormatExchange exchange, FormatPipeline pipeline) throws IOException {
        Path absolute=path.toAbsolutePath();
        Path target=absolute.getParent()==null ? absolute.toRealPath() :
                absolute.getParent().toRealPath().resolve(absolute.getFileName());
        // Prepara los bytes antes de iniciar el hijo. El worker conserva su propiedad hasta completar la escritura.
        byte[] bytes;
        var b=ByteBuffer.allocate(4096);
        try {
            var output=new OutputStream() {
                /**
                 * Escribe los datos de bootstrap en el pipe.
                 *
                 * @param n valor numérico que se procesa
                 */
                public void write(int n) { b.put((byte)n); }
                /**
                 * Escribe el tramo solicitado en el stream del candidato.
                 *
                 * @param data bytes del intercambio
                 * @param off posición inicial del tramo
                 * @param len longitud del tramo
                 */
                public void write(byte[] data,int off,int len) { b.put(data,off,len); }
            };
            input.write(output);
            bytes=used(b);
        } finally { Arrays.fill(b.array(),(byte)0); }
        Bootstrap.Result result;
        try {
            if (System.nanoTime() >= limit)
                throw new StartupFailure(new Bootstrap.Result(2,Bootstrap.ZERO,Bootstrap.ZERO));
            var processes = pipeline.start(target);
            result = exchange.transfer(processes.getFirst(), processes.getLast(), bytes, limit);
        } finally { Arrays.fill(bytes,(byte)0); }
        if(result.code()!=0) throw new StartupFailure(result);
        try { return discover(target,limit,result); }
        catch(IOException e) { throw new StartupFailure(new Bootstrap.Result(4,result.disk(),result.instance())); }
    }
    /**
     * Construye el fallo por vencimiento del plazo de arranque.
     *
     * @param result resultado observado
     * @return fallo de arranque con su resultado
     */
    private static StartupFailure startupTimeout(Bootstrap.Result result) {
        if(result==null) return new StartupFailure(new Bootstrap.Result(3,Bootstrap.ZERO,Bootstrap.ZERO));
        return new StartupFailure(result.code()==0 ? new Bootstrap.Result(4,result.disk(),result.instance()) : result);
    }
    /**
     * Lee la confirmación privada del bootstrap.
     *
     * @param candidateOutput salida privada del candidato
     * @return resultado del intercambio
     * @throws StartupFailure si el bootstrap no confirma el arranque
     */
    static Bootstrap.Result acknowledgement(InputStream candidateOutput) throws StartupFailure {
        try { return Bootstrap.Result.read(candidateOutput); }
        catch(IOException lost) { throw startupTimeout(null); }
    }

    /**
     * Descubre y autentica la instancia anunciada.
     *
     * @param path ruta de la imagen en el host
     * @param limit límite de tiempo de la operación
     * @param candidate estado candidato que se comprueba
     * @return cliente conectado al Runtime
     * @throws IOException si falla la operación de entrada o salida
     */
    private static RuntimeClient discover(Path path,long limit,Bootstrap.Result candidate) throws IOException {
        boolean launched=candidate!=null;
        long backoff=10;
        while(System.nanoTime()<limit) {
            try(var d=Discovery.read(path)) {
                if(candidate!=null && (!candidate.disk().equals(d.disk()) || !candidate.instance().equals(d.instance())))
                    throw new Protocol();
                Socket socket=new Socket();
                try {
                    int millis=(int)Math.max(1,Math.min(1000,TimeUnit.NANOSECONDS.toMillis(limit-System.nanoTime())));
                    socket.connect(new InetSocketAddress(Discovery.LOOPBACK,d.port()),millis);
                    return new RuntimeClient(socket,d,handshake(socket,d,true,limit));
                } catch(IOException | RuntimeException e) { RuntimeWire.close(socket); throw e; }
            } catch(Failure e) {
                if(e.code==CONNECTION_LIMIT) throw e;
            } catch(IOException e) {
                if(!launched && System.nanoTime()<limit) {
                    launched=true; start(path,false).getOutputStream().close();
                }
            }
            try { TimeUnit.NANOSECONDS.sleep(Math.min(TimeUnit.MILLISECONDS.toNanos(backoff),Math.max(0,limit-System.nanoTime()))); }
            catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new InterruptedIOException(); }
            backoff=Math.min(backoff*2,250);
        }
        throw new Failure(RUNTIME_UNAVAILABLE,0);
    }
    /**
     * Abre una Session autenticada.
     *
     * @param name nombre exacto que se procesa
     * @param password contraseña recibida
     * @return contexto de la Session
     * @throws IOException si falla la operación de entrada o salida
     */
    public Context login(String name,char[] password) throws IOException { return credentials(LOGIN,name,password); }
    /**
     * Cambia la identidad de la Session actual.
     *
     * @param name nombre exacto que se procesa
     * @param password contraseña recibida
     * @return contexto de la Session
     * @throws IOException si falla la operación de entrada o salida
     */
    public Context switchIdentity(String name,char[] password) throws IOException { return credentials(SWITCH_IDENTITY,name,password); }
    /**
     * Codifica las credenciales para la operación indicada.
     *
     * @param type tipo que selecciona la operación
     * @param name nombre exacto que se procesa
     * @param password contraseña recibida
     * @return contexto de la Session
     * @throws IOException si falla la operación de entrada o salida
     */
    private Context credentials(int type,String name,char[] password) throws IOException {
        var b=ByteBuffer.allocate(548);
        try {
            putText(b,CharBuffer.wrap(name),32); putText(b,CharBuffer.wrap(password),512);
            return context(request(type,used(b),SESSION));
        } finally { Arrays.fill(b.array(),(byte)0); }
    }
    /**
     * Solicita el contexto vigente de la Session.
     *
     * @return contexto de la Session
     * @throws IOException si falla la operación de entrada o salida
     */
    public Context session() throws IOException { return context(request(GET_SESSION,EMPTY,SESSION)); }

    public record Profile(String username, String fullName, int uid, String group,
                          String volume, String cwdPath) {}

    /**
     * Solicita el perfil vigente.
     *
     * @return perfil del usuario y su contexto
     * @throws IOException si falla la operación de entrada o salida
     */
    public Profile profile() throws IOException {
        var b=ByteBuffer.wrap(request(GET_PROFILE,EMPTY,PROFILE));
        String username=text(b,MAX_NAME);
        String fullName=text(b,MAX_FULL_NAME);
        if(b.remaining()<4) throw new Protocol();
        int uid=b.getInt();
        String group=text(b,MAX_NAME);
        String volume=text(b,MAX_VOLUME);
        String cwdPath=text(b,MAX_PATH);
        end(b);
        return new Profile(username,fullName,uid,group,volume,cwdPath);
    }

    /**
     * Solicita la creación del usuario y su HOME. El grupo vacío selecciona users como grupo primario
     * predeterminado.
     *
     * @param username nombre de cuenta
     * @param group grupo asociado
     * @param fullName nombre completo del usuario
     * @param password contraseña recibida
     * @param confirmation confirmación de la nueva contraseña
     * @throws IOException si falla la operación de entrada o salida
     */
    public void createUser(String username,String group,String fullName,char[] password,char[] confirmation)
            throws IOException {
        var b=ByteBuffer.allocate(34+34+130+514+514);
        try {
            putText(b,CharBuffer.wrap(username),MAX_NAME);
            putText(b,CharBuffer.wrap(group),MAX_NAME);
            putText(b,CharBuffer.wrap(fullName),MAX_FULL_NAME);
            putText(b,CharBuffer.wrap(password),MAX_PASSWORD);
            putText(b,CharBuffer.wrap(confirmation),MAX_PASSWORD);
            mutate(USERADD,used(b));
        } finally { Arrays.fill(b.array(),(byte)0); }
    }

    /**
     * Solicita la creación de un grupo.
     *
     * @param name nombre exacto que se procesa
     * @throws IOException si falla la operación de entrada o salida
     */
    public void createGroup(String name) throws IOException {
        var b=ByteBuffer.allocate(34);
        putText(b,CharBuffer.wrap(name),MAX_NAME);
        mutate(GROUPADD,used(b));
    }

    /**
     * Solicita el cambio de contraseña. La contraseña actual queda vacía cuando root restablece otra
     * cuenta.
     *
     * @param username nombre de cuenta
     * @param current credencial o estado vigente
     * @param password contraseña recibida
     * @param confirmation confirmación de la nueva contraseña
     * @throws IOException si falla la operación de entrada o salida
     */
    public void changePassword(String username,char[] current,char[] password,char[] confirmation) throws IOException {
        var b=ByteBuffer.allocate(34+514+514+514);
        try {
            putText(b,CharBuffer.wrap(username),MAX_NAME);
            putText(b,CharBuffer.wrap(current),MAX_PASSWORD);
            putText(b,CharBuffer.wrap(password),MAX_PASSWORD);
            putText(b,CharBuffer.wrap(confirmation),MAX_PASSWORD);
            mutate(PASSWD,used(b));
        } finally { Arrays.fill(b.array(),(byte)0); }
    }

    /**
     * Envía una operación de mutación y valida la respuesta. Si se pierde la respuesta a una mutación
     * persistente, su resultado es desconocido y no se reintenta.
     *
     * @param type tipo que selecciona la operación
     * @param data bytes del intercambio
     * @throws IOException si falla la operación de entrada o salida
     */
    private void mutate(int type,byte[] data) throws IOException {
        try {
            request(type,data,OK);
        } catch(Failure e) {
            throw e;
        } catch(IOException lost) {
            throw new IOException("OUTCOME_UNKNOWN",lost);
        }
    }
    // FS-F08 — Operaciones sobre recursos.

    /**
     * Solicita la creación conjunta de directorios.
     *
     * @param paths rutas de la solicitud
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public void makeDirectories(List<String> paths) throws IOException {
        if(paths.isEmpty() || paths.size()>0xFFFF) throw new IllegalArgumentException("mkdir needs 1 to 65535 paths");
        int frameLimit=8*1024*1024;
        var b=ByteBuffer.allocate((int)Math.min(2L+paths.size()*(2L+MAX_PATH),frameLimit));
        b.putShort((short)paths.size());
        try {
            for(String path:paths) {
                putText(b,CharBuffer.wrap(path),MAX_PATH);
            }
        } catch(BufferOverflowException tooLarge) {
            throw new IllegalArgumentException("mkdir paths exceed the 8 MiB request limit");
        }
        mutate(MKDIR,used(b));
    }

    /**
     * Solicita la creación de un archivo vacío.
     *
     * @param path ruta virtual del recurso
     * @throws IOException si falla la operación de entrada o salida
     */
    public void touch(String path) throws IOException {
        mutate(TOUCH,pathPayload(path));
    }

    /**
     * El tipo usa los códigos D02 FILE 1, DIRECTORY 2 y SYMBOLIC_LINK 3. Sólo el link tiene
     * texto de destino.
     */
    public record Listed(int depth,boolean denied,int type,int mode,String owner,String group,
                         long size,long modified,String name,String target) {}

    /**
     * Recoge las filas del listado.
     *
     * @param path ruta virtual del recurso
     * @param recursive indica si se incluyen descendientes
     * @return filas visibles del listado
     * @throws IOException si falla la operación de entrada o salida
     */
    public List<Listed> list(String path,boolean recursive) throws IOException {
        var all=new ArrayList<Listed>();
        listPages(path,recursive,all::addAll);
        return all;
    }

    /**
     * Entrega cada página al consumidor y continúa con el cursor recibido.
     *
     * @param path ruta virtual del recurso
     * @param recursive indica si se incluyen descendientes
     * @param consumer consumidor de las páginas recibidas
     * @throws IOException si falla la operación de entrada o salida
     */
    public void listPages(String path,boolean recursive,java.util.function.Consumer<List<Listed>> consumer)
            throws IOException {
        UUID token=Bootstrap.ZERO;
        do {
            byte[] query=flaggedPath(recursive,path);
            var payload=ByteBuffer.allocate(query.length+16).put(query);
            uuid(payload,token);
            var b=ByteBuffer.wrap(request(LIST_PAGE,payload.array(),LIST_ROWS));
            token=uuid(b);
            consumer.accept(decodeRows(b));
        } while (!token.equals(Bootstrap.ZERO));
    }

    /**
     * Decodifica las filas de la página de listado.
     *
     * @param b buffer de datos binarios
     * @return filas visibles del listado
     * @throws IOException si falla la operación de entrada o salida
     */
    private static List<Listed> decodeRows(ByteBuffer b) throws IOException {
        if(b.remaining()<4) throw new Protocol();
        int count=b.getInt();
        if(count<0) throw new Protocol();
        var items=new ArrayList<Listed>();
        for(int i=0;i<count;i++) {
            if(b.remaining()<6) throw new Protocol();
            int depth=Short.toUnsignedInt(b.getShort());
            int flags=Byte.toUnsignedInt(b.get());
            int type=Byte.toUnsignedInt(b.get());
            int mode=Short.toUnsignedInt(b.getShort());
            if(flags>1 || type<1 || type>3 || mode>63) throw new Protocol();
            String owner=text(b,MAX_NAME);
            String group=text(b,MAX_NAME);
            if(b.remaining()<16) throw new Protocol();
            long size=b.getLong();
            long modified=b.getLong();
            String name=text(b,MAX_PATH);
            String target=text(b,MAX_PATH);
            if(target.isEmpty()==(type==3)) throw new Protocol();
            items.add(new Listed(depth,flags==1,type,mode,owner,group,size,modified,name,target));
        }
        end(b);
        return items;
    }

    /**
     * Solicita la eliminación de los destinos.
     *
     * @param pathOrPattern ruta con posible glob en su último componente
     * @param recursive indica si se incluyen descendientes
     * @throws IOException si falla la operación de entrada o salida
     */
    public void remove(String pathOrPattern,boolean recursive) throws IOException {
        mutate(REMOVE,flaggedPath(recursive,pathOrPattern));
    }

    /**
     * Solicita mover o renombrar el recurso.
     *
     * @param source origen de la operación
     * @param destination destino de la operación
     * @throws IOException si falla la operación de entrada o salida
     */
    public void move(String source,String destination) throws IOException {
        var b=ByteBuffer.allocate(2*(2+MAX_PATH));
        putText(b,CharBuffer.wrap(source),MAX_PATH);
        putText(b,CharBuffer.wrap(destination),MAX_PATH);
        mutate(MOVE,used(b));
    }

    public record Search(List<String> paths,int skipped,boolean truncated) {}

    /**
     * Solicita las coincidencias de nombre accesibles.
     *
     * @param name nombre exacto que se procesa
     * @param path ruta virtual del recurso
     * @return coincidencias y subárboles omitidos
     * @throws IOException si falla la operación de entrada o salida
     */
    public Search whereis(String name,String path) throws IOException {
        var request=ByteBuffer.allocate(2+MAX_ENTRY_NAME+2+MAX_PATH);
        putText(request,CharBuffer.wrap(name),MAX_ENTRY_NAME);
        putText(request,CharBuffer.wrap(path),MAX_PATH);
        var b=ByteBuffer.wrap(request(WHEREIS,used(request),MATCHES));
        int truncated=Byte.toUnsignedInt(b.get());
        int skipped=b.getInt();
        int count=b.getInt();
        if(truncated>1 || skipped<0 || count<0) throw new Protocol();
        var paths=new ArrayList<String>();
        for(int i=0;i<count;i++) {
            paths.add(text(b,MAX_PATH));
        }
        end(b);
        return new Search(paths,skipped,truncated==1);
    }

    // FS-F09 — Links y permisos.

    /**
     * Solicita la creación de un symbolic link.
     *
     * @param target destino solicitado
     * @param linkPath ruta del nuevo symbolic link
     * @throws IOException si falla la operación de entrada o salida
     */
    public void link(String target,String linkPath) throws IOException {
        var b=ByteBuffer.allocate(2*(2+MAX_PATH));
        putText(b,CharBuffer.wrap(target),MAX_PATH);
        putText(b,CharBuffer.wrap(linkPath),MAX_PATH);
        mutate(LINK,used(b));
    }

    /**
     * Solicita cambiar los permisos del recurso. El modo contiene seis bits de propietario y grupo,
     * entre 00 y 77 en octal.
     *
     * @param mode máscara de permisos de propietario y grupo
     * @param path ruta virtual del recurso
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public void changeMode(int mode,String path) throws IOException {
        if(mode<0 || mode>077) throw new IllegalArgumentException("Invalid mode");
        var b=ByteBuffer.allocate(1+2+MAX_PATH);
        b.put((byte)mode);
        putText(b,CharBuffer.wrap(path),MAX_PATH);
        mutate(CHMOD,used(b));
    }

    /**
     * Solicita cambiar el propietario.
     *
     * @param username nombre de cuenta
     * @param path ruta virtual del recurso
     * @param recursive indica si se incluyen descendientes
     * @throws IOException si falla la operación de entrada o salida
     */
    public void changeOwner(String username,String path,boolean recursive) throws IOException {
        mutate(CHOWN,namedPath(recursive,username,path));
    }

    /**
     * Solicita cambiar el grupo.
     *
     * @param groupName nombre del grupo
     * @param path ruta virtual del recurso
     * @param recursive indica si se incluyen descendientes
     * @throws IOException si falla la operación de entrada o salida
     */
    public void changeGroup(String groupName,String path,boolean recursive) throws IOException {
        mutate(CHGRP,namedPath(recursive,groupName,path));
    }

    /**
     * Codifica nombre, ruta y opción recursiva.
     *
     * @param recursive indica si se incluyen descendientes
     * @param name nombre exacto que se procesa
     * @param path ruta virtual del recurso
     * @return bytes de nombre, ruta y opción recursiva
     * @throws IOException si falla la operación de entrada o salida
     */
    private static byte[] namedPath(boolean recursive,String name,String path) throws IOException {
        var b=ByteBuffer.allocate(1+2+MAX_NAME+2+MAX_PATH);
        b.put((byte)(recursive ? 1 : 0));
        putText(b,CharBuffer.wrap(name),MAX_NAME);
        putText(b,CharBuffer.wrap(path),MAX_PATH);
        return used(b);
    }

    // FS-F10 — Acceso a archivos.

    /**
     * Abre un READ handle en el Runtime. Abre el archivo regular siguiendo el link final. La Session
     * entra en READER con un READ handle.
     *
     * @param path ruta virtual del recurso
     * @return identificador de la instancia o handle solicitado
     * @throws IOException si falla la operación de entrada o salida
     */
    public UUID openRead(String path) throws IOException {
        return uuid(ByteBuffer.wrap(request(OPEN_READ,pathPayload(path),OPENED)));
    }

    /**
     * Solicita un rango del archivo abierto. Obtiene hasta length bytes desde offset. Una lectura
     * corta indica fin del archivo.
     *
     * @param handle identificador del handle de la Session
     * @param offset desplazamiento inicial en bytes
     * @param length longitud solicitada
     * @return bytes leídos desde el offset solicitado
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public byte[] readRange(UUID handle,long offset,int length) throws IOException {
        if(length<1 || length>MAX_READ) throw new IllegalArgumentException("Invalid read length");
        var b=ByteBuffer.allocate(28);
        uuid(b,handle);
        b.putLong(offset).putInt(length);
        byte[] data=request(READ_RANGE,b.array(),DATA);
        if(data.length>length) throw new Protocol();
        return data;
    }

    /**
     * Abre un handle exclusivo para edición. Abre el archivo regular con WRITE handle exclusivo y
     * r+w. La Session entra en EDITOR.
     *
     * @param path ruta virtual del recurso
     * @return identificador de la instancia o handle solicitado
     * @throws IOException si falla la operación de entrada o salida
     */
    public UUID openEdit(String path) throws IOException {
        return uuid(ByteBuffer.wrap(request(OPEN_EDIT,pathPayload(path),OPENED)));
    }

    /**
     * Envía el contenido completo al handle de edición. Reemplaza todo el contenido del FCB
     * vinculado. Si se pierde la respuesta, el resultado es desconocido.
     *
     * @param handle identificador del handle de la Session
     * @param content contenido del recurso en bytes
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public void save(UUID handle,byte[] content) throws IOException {
        if(content.length>MAX_EDIT) throw new IllegalArgumentException("The editor content exceeds 1 MiB");
        var b=ByteBuffer.allocate(16+content.length);
        uuid(b,handle);
        b.put(content);
        mutate(SAVE,b.array());
    }

    /**
     * Solicita el cierre del handle. Libera el handle y devuelve la Session a COMMAND.
     *
     * @param handle identificador del handle de la Session
     * @throws IOException si falla la operación de entrada o salida
     */
    public void closeFile(UUID handle) throws IOException {
        var b=ByteBuffer.allocate(16);
        uuid(b,handle);
        request(CLOSE,b.array(),OK);
    }

    /**
     * Solicita el número de archivos distintos abiertos. Total de archivos distintos abiertos en
     * cualquier Session.
     *
     * @return el número de archivos distintos abiertos
     * @throws IOException si falla la operación de entrada o salida
     */
    public int openFiles() throws IOException {
        return decodeOpenFiles(request(FILES_OPEN,EMPTY,OPEN_FILES));
    }

    /**
     * Decodifica la cantidad de archivos abiertos.
     *
     * @param data bytes del intercambio
     * @return la cantidad de archivos abiertos
     * @throws IOException si falla la operación de entrada o salida
     */
    static int decodeOpenFiles(byte[] data) throws IOException {
        if(data.length!=4) throw new Protocol();
        int files=ByteBuffer.wrap(data).getInt();
        if(files<0) throw new Protocol();
        return files;
    }

    // FS-F12 — Consultas de sólo lectura.

    /**
     * Solicita un informe de inspección estructural.
     *
     * @param args argumentos de la llamada
     * @param page página solicitada
     * @return informe con sus campos ordenados
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    public Report inspection(List<String> args,int page) throws IOException {
        if(args.isEmpty() || args.size()>3) throw new IllegalArgumentException("Uso: inspectFS subcomando [argumentos]");
        var b=ByteBuffer.allocate(5+args.size()*(2+MAX_PATH));
        b.putInt(page).put((byte)args.size());
        for(String arg:args) putText(b,CharBuffer.wrap(arg),MAX_PATH);
        return Report.decode(request(INSPECT,used(b),REPORT));
    }

    /**
     * Solicita el informe de archivos abiertos.
     *
     * @return informe con sus campos ordenados
     * @throws IOException si falla la operación de entrada o salida
     */
    public Report openReport() throws IOException {
        return Report.decode(request(OFT_REPORT,new byte[4],REPORT));
    }

    /**
     * Solicita los metadatos del recurso por ruta.
     *
     * @param path ruta virtual del recurso
     * @param page página solicitada
     * @return informe con sus campos ordenados
     * @throws IOException si falla la operación de entrada o salida
     */
    public Report viewFcb(String path,int page) throws IOException {
        var b=ByteBuffer.allocate(6+MAX_PATH).putInt(page);
        putText(b,CharBuffer.wrap(path),MAX_PATH);
        return Report.decode(request(FCB_PAGE,used(b),REPORT));
    }

    /**
     * Solicita el informe global de almacenamiento.
     *
     * @return informe con sus campos ordenados
     * @throws IOException si falla la operación de entrada o salida
     */
    public Report info() throws IOException {
        return Report.decode(request(INFO,EMPTY,REPORT));
    }

    /**
     * Solicita la primera página de metadatos del FCB.
     *
     * @param path ruta virtual del recurso
     * @return informe con sus campos ordenados
     * @throws IOException si falla la operación de entrada o salida
     */
    public Report viewFcb(String path) throws IOException {
        return Report.decode(request(VIEW_FCB,pathPayload(path),REPORT));
    }

    /**
     * Codifica una ruta para la solicitud.
     *
     * @param path ruta virtual del recurso
     * @return bytes de una ruta para la solicitud
     * @throws IOException si falla la operación de entrada o salida
     */
    private static byte[] pathPayload(String path) throws IOException {
        var b=ByteBuffer.allocate(2+MAX_PATH);
        putText(b,CharBuffer.wrap(path),MAX_PATH);
        return used(b);
    }

    /**
     * Codifica una ruta con su flag de operación.
     *
     * @param recursive indica si se incluyen descendientes
     * @param path ruta virtual del recurso
     * @return bytes de una ruta con su flag de operación
     * @throws IOException si falla la operación de entrada o salida
     */
    private static byte[] flaggedPath(boolean recursive,String path) throws IOException {
        var b=ByteBuffer.allocate(1+2+MAX_PATH);
        b.put((byte)(recursive ? 1 : 0));
        putText(b,CharBuffer.wrap(path),MAX_PATH);
        return used(b);
    }

    /**
     * Solicita cambiar el CWD de la Session.
     *
     * @param path ruta virtual del recurso
     * @return contexto de la Session
     * @throws IOException si falla la operación de entrada o salida
     */
    public Context setCwd(String path) throws IOException {
        var b=ByteBuffer.allocate(4098); putText(b,CharBuffer.wrap(path),4096);
        return context(request(SET_CWD,used(b),SESSION));
    }
    /**
     * Obtiene el contexto de trabajo actual.
     *
     * @param data bytes del intercambio
     * @return contexto de la Session
     * @throws IOException si falla la operación de entrada o salida
     */
    private Context context(byte[] data) throws IOException {
        var b=ByteBuffer.wrap(data);
        var c=new Context(uuid(b),Byte.toUnsignedInt(b.get()),b.getInt(),b.getInt(),b.getInt());
        if(c.state()!=2 || c.uid()<0 || c.uid()>=128 || c.home()<1 || c.cwd()<0) {
            RuntimeWire.close(socket);
            throw new Protocol();
        }
        return c;
    }
    /**
     * Envía una solicitud y valida la respuesta correspondiente.
     *
     * @param type tipo que selecciona la operación
     * @param data bytes del intercambio
     * @param response tipo de respuesta esperado
     * @return payload validado de la respuesta
     * @throws IOException si falla la operación de entrada o salida
     */
    private synchronized byte[] request(int type,byte[] data,int response) throws IOException {
        try {
            if(last==Long.MAX_VALUE) throw new Protocol();
            send(socket.getOutputStream(),type,++last,data);
            try(var f=read(socket.getInputStream(),0,last,t->t==response || t==ERROR)) {
                if(f.type()==ERROR) {
                    var b=f.payload(); int code=Short.toUnsignedInt(b.getShort()), outcome=Byte.toUnsignedInt(b.get());
                    if(code<1 || code>MAX_ERROR_CODE || outcome>2) throw new Protocol();
                    throw new Failure(code,outcome);
                }
                return f.data().clone();
            }
        } catch(Failure e) { throw e; }
        catch(Protocol e) { RuntimeWire.close(socket); throw e; }
        catch(IOException e) {
            RuntimeWire.close(socket);
            // OSFB dispone de un recibo independiente para el bootstrap.
            throw new IOException("IPC_LOST",e);
        }
        finally { Arrays.fill(data,(byte)0); }
    }
    /**
     * Solicita el fin de la Session.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
    public void exit() throws IOException { try { request(EXIT,EMPTY,OK); } finally { close(); } }
    /**
     * Cierra la conexión del cliente.
     *
     * @throws IOException si falla la operación de entrada o salida
     */
    public void close() throws IOException { socket.close(); }
}
