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

/** Operational client boundary. The exclusively owned storage and its actor-free primitives stay private. */
public final class OperationalFileSystem implements AutoCloseable {
    private final IndexedStorage storage;

    private OperationalFileSystem(IndexedStorage storage) { this.storage = storage; }

    public static final class Actor {
        private final OperationalFileSystem authority;
        private final int uid;
        private Actor(OperationalFileSystem authority, int uid) { this.authority = authority; this.uid = uid; }
        public int uid() { return uid; }
    }

    public static OperationalFileSystem format(Path path, DiskGeometry geometry, String volume,
                                              char[] password, char[] confirmation) throws IOException {
        return format(path, geometry, volume, password, confirmation, step -> {});
    }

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
                            // Under this exclusion the owner is still open; only failed rollback can fault it.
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

    public static OperationalFileSystem mount(Path path) throws IOException {
        return mount(path, step -> {});
    }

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

    static void validateIdentities(IndexedStorage storage) throws IOException {
        try (var tx = storage.begin()) { tx.identities().validate(tx.hierarchy()); }
    }

    private static void closeOnFailure(IndexedStorage storage, Throwable failure) {
        try { storage.close(); } catch (IOException e) { failure.addSuppressed(e); }
    }

    private static SecurityException denied() { return new SecurityException("Access denied"); }

    private User actor(Actor actor, IdentityCatalog catalog) {
        if (actor == null || actor.authority != this || catalog.users[actor.uid] == null) throw denied();
        return catalog.users[actor.uid];
    }

    private void root(Actor actor, IdentityCatalog catalog) {
        if (actor(actor, catalog).uid() != 0) throw denied();
    }

    private record Snapshot(User user, Credential credential) implements AutoCloseable {
        @Override public void close() { credential.close(); }
    }

    private Snapshot snapshot(User u, IndexedStorage.Transaction tx) throws IOException {
        // Verify a fixed-size dummy credential for unknown names through the same KDF.
        Credential credential = u == null ? new Credential(new byte[16], new byte[32]) : tx.credential(u.uid());
        return new Snapshot(u, credential);
    }

    private boolean current(Snapshot snapshot, IdentityCatalog ids, IndexedStorage.Transaction tx) throws IOException {
        User u = snapshot.user();
        if (u == null || !u.equals(ids.users[u.uid()])) return false;
        try (Credential now = tx.credential(u.uid())) { return now.same(snapshot.credential()); }
    }

    public Actor authenticate(String username, char[] password) throws IOException {
        return authenticate(username, password, null, (actor, home) -> actor);
    }

    @FunctionalInterface
    interface Publication<T> { T publish(Actor actor, int home) throws IOException; }

    public VirtualDisk.Owner owner() throws IOException {
        synchronized (storage) { storage.ready(); return storage.owner(); }
    }

    public boolean faulted() { return storage.faulted(); }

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

    public User createUser(Actor actor, String username, String fullName, String primaryGroup,
                           char[] password, char[] confirmation) throws IOException {
        return createUser(actor, username, fullName, primaryGroup, password, confirmation, null);
    }

    /** The coordination lock, when given, is held only around storage phases, never during the KDF. */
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

    private static void lock(Lock coordination) {
        if (coordination != null) coordination.lock();
    }

    private static void unlock(Lock coordination) {
        if (coordination != null) coordination.unlock();
    }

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

    public void changePassword(Actor actor, String username, char[] oldPassword,
                               char[] password, char[] confirmation) throws IOException {
        changePassword(actor, username, oldPassword, password, confirmation, null);
    }

    /** The coordination lock, when given, is held only around storage phases, never during the KDF. */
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

    /** Non-secret description of the authenticated caller and its current directory. */
    public record Profile(String username, String fullName, int uid, String group,
                          String volume, String homePath, String cwdPath) {}

    public Profile profile(Actor actor, int cwd) throws IOException {
        synchronized (storage) {
            User user;
            Group group;
            try (var tx = storage.begin()) {
                var ids = tx.identities();
                user = actor(actor, ids);
                group = ids.groups[user.gid()];
            }
            String homePath = storage.absolutePath(user.home());
            String cwdPath = storage.absolutePath(cwd);
            String volume = storage.volume();
            return new Profile(user.name(), user.fullName(), user.uid(), group.name(), volume, homePath, cwdPath);
        }
    }

    private User activeActor(Actor actor) throws IOException {
        try (var tx = storage.begin()) { return actor(actor, tx.identities()); }
    }

    public List<DirectoryEntry> list(Actor actor, int cwd, String path) throws IOException {
        synchronized (storage) {
            User u = activeActor(actor);
            var tree = storage.hierarchy();
            Fcb dir = tree.resolveAuthorized(cwd, path, FOLLOW_FINAL_LINK, u).resource();
            u.require(dir, 5);
            return List.copyOf(tree.entries(dir.id()));
        }
    }

    public int directory(Actor actor, int cwd, String path) throws IOException {
        synchronized (storage) {
            User user = activeActor(actor);
            Fcb target = storage.hierarchy().resolveAuthorized(cwd, path, FOLLOW_FINAL_LINK, user).resource();
            // A file (or a link to one) is the wrong type, whatever its permission bits say.
            if (target.type() != Fcb.Type.DIRECTORY) throw new DirectoryHierarchy.InvalidType();
            user.require(target, 1);
            return target.id();
        }
    }

    public int regularFile(Actor actor, int cwd, String path, boolean write) throws IOException {
        // A WRITE handle is the editor's: it loads the content too, so it needs r+w.
        synchronized (storage) { return file(actor, cwd, path, write ? 6 : 4).id(); }
    }

    private Fcb file(Actor actor, int cwd, String path, int mask) throws IOException {
        User u = activeActor(actor);
        Fcb fcb = storage.hierarchy().resolveAuthorized(cwd, path, FOLLOW_FINAL_LINK, u).resource();
        // A directory is the wrong type, whatever its permission bits say.
        if (fcb.type() != Fcb.Type.FILE) throw new DirectoryHierarchy.InvalidType();
        u.require(fcb, mask);
        return fcb;
    }

    public byte[] read(Actor actor, int cwd, String path, long offset, int length) throws IOException {
        synchronized (storage) { return storage.read(file(actor, cwd, path, 4).id(), offset, length); }
    }

    /**
     * Reads up to maximum bytes of an open file. The handle binds the FCB, so its current path is
     * reconstructed and authorized again on every read: a revoked permission exposes no more bytes.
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
     * Saves the editor buffer into the FCB its handle bound, never into whatever the original path
     * names now. Same revalidation as readOpened, with w; one atomic replacement with rollback.
     */
    public void writeOpened(Actor actor, int fcbId, byte[] content) throws IOException {
        synchronized (storage) {
            openedFile(actor, fcbId, 2);
            storage.replace(fcbId, content);
        }
    }

    /** The open FCB reached again from root through its current path, authorized for mask. */
    private Fcb openedFile(Actor actor, int fcbId, int mask) throws IOException {
        User user = activeActor(actor);
        var tree = storage.hierarchy();
        Fcb fcb = tree.resolveAuthorized(0, tree.path(fcbId), NO_FOLLOW_FINAL_LINK, user).resource();
        if (fcb.id() != fcbId || fcb.type() != Fcb.Type.FILE) throw denied();
        user.require(fcb, mask);
        return fcb;
    }

    /** Root-only detail of one open handle: who opened it and where the file is now. */
    public record OpenFile(String username, String path) {}

    public OpenFile openFile(Actor viewer, int openerUid, int fcbId) throws IOException {
        synchronized (storage) {
            String username;
            try (var tx = storage.begin()) {
                var ids = tx.identities();
                root(viewer, ids);
                username = ids.users[openerUid].name();
            }
            return new OpenFile(username, storage.absolutePath(fcbId));
        }
    }

    // ---- FS-F12 read-only views ----------------------------------------------------------

    /** infoFS: global figures for any authenticated caller. */
    Report info(Actor actor, Inspection.Activity activity) throws IOException {
        synchronized (storage) {
            Caller caller = caller(actor);
            var inspection = new Inspection(storage, storage.hierarchy(), caller.identities(), activity);
            return inspection.info();
        }
    }

    /** viewFCB: the metadata and blocks of one resource the caller may read. */
    Report viewFcb(Actor actor, int cwd, String path, Inspection.Activity activity) throws IOException {
        synchronized (storage) {
            Caller caller = caller(actor);
            var inspection = new Inspection(storage, storage.hierarchy(), caller.identities(), activity);
            return inspection.viewFcb(caller.user(), cwd, path);
        }
    }

    /** inspectFS: read-only internal structures, root only. */
    Report inspect(Actor actor, int cwd, int view, int start, int count, String path,
                   Inspection.Activity activity) throws IOException {
        synchronized (storage) {
            Caller caller = caller(actor);
            if (caller.user().uid() != 0) throw denied();
            var inspection = new Inspection(storage, storage.hierarchy(), caller.identities(), activity);
            return inspection.inspect(caller.user(), cwd, view, start, count, path);
        }
    }

    public void write(Actor actor, int cwd, String path, byte[] content) throws IOException {
        synchronized (storage) { storage.replace(file(actor, cwd, path, 2).id(), content); }
    }

    /** Structural empty-child primitive for protected clients. */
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

    // ---- FS-F08 resource operations -----------------------------------------------------

    /** Rejected because the resource is a permanent system directory or a registered HOME. */
    public static final class ProtectedResource extends IllegalArgumentException {
        ProtectedResource() { super("Protected resource"); }
    }

    /** Rejected because a session holds an open handle on the resource. */
    public static final class ResourceOpen extends IllegalArgumentException {
        ResourceOpen() { super("Resource is open"); }
    }

    /** Rejected because the resource is the current directory of a session. */
    public static final class DirectoryInUse extends IllegalArgumentException {
        DirectoryInUse() { super("Directory is a current working directory"); }
    }

    /** Volatile Runtime state that deletion must respect: FCBs with open handles and session CWDs. */
    public record InUse(Set<Integer> openFiles, Set<Integer> workingDirectories) {
        public static final InUse NONE = new InUse(Set.of(), Set.of());
    }

    /** One listed resource. depth 0 is a direct child of the listed directory; target is empty unless a link. */
    public record Listed(int depth, String name, Fcb fcb, String owner, String group, boolean denied, String target) {}

    /** Absolute paths of exact-name matches, plus how many subtrees were skipped for lack of access. */
    public record Search(List<String> paths, int skipped) {}

    private record Caller(User user, IdentityCatalog identities) {}

    private Caller caller(Actor actor) throws IOException {
        try (var tx = storage.begin()) {
            var ids = tx.identities();
            return new Caller(actor(actor, ids), ids);
        }
    }

    private static boolean permits(User user, Fcb resource, int mask) {
        try {
            user.require(resource, mask);
            return true;
        } catch (SecurityException denied) {
            return false;
        }
    }

    /** Creates every directory or none. Later paths may use directories created earlier in the same call. */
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
     * Lists a directory (r+x) in order directories, files, links, then name. Recursive listing is
     * a preorder walk that descends only into directories with r+x and marks the others as denied.
     * A non-directory path lists only itself, named as given; a final link is listed, not followed.
     */
    public List<Listed> listing(Actor actor, int cwd, String path, boolean recursive) throws IOException {
        synchronized (storage) {
            Caller caller = caller(actor);
            User user = caller.user();
            var tree = storage.hierarchy();
            Fcb target = tree.resolveAuthorized(cwd, path, NO_FOLLOW_FINAL_LINK, user).resource();
            var result = new ArrayList<Listed>();
            if (target.type() != Fcb.Type.DIRECTORY) {
                result.add(listed(caller, tree, 0, path, target, false));
                return result;
            }
            user.require(target, 5);
            var pending = new ArrayDeque<Listed>();
            pushChildren(pending, caller, tree, target.id(), 0);
            while (!pending.isEmpty()) {
                Listed item = pending.pop();
                boolean directory = item.fcb().type() == Fcb.Type.DIRECTORY;
                boolean descend = recursive && directory && permits(user, item.fcb(), 5);
                boolean denied = recursive && directory && !descend;
                result.add(denied ? listed(caller, tree, item.depth(), item.name(), item.fcb(), true) : item);
                if (descend) pushChildren(pending, caller, tree, item.fcb().id(), item.depth() + 1);
            }
            return result;
        }
    }

    private static Listed listed(Caller caller, DirectoryHierarchy tree, int depth, String name, Fcb fcb,
                                 boolean denied) {
        String owner = caller.identities().users[fcb.owner()].name();
        String group = caller.identities().groups[fcb.group()].name();
        String target = fcb.type() == Fcb.Type.SYMBOLIC_LINK ? tree.linkTarget(fcb.id()) : "";
        return new Listed(depth, name, fcb, owner, group, denied, target);
    }

    private static int typeOrder(Fcb fcb) {
        return switch (fcb.type()) {
            case DIRECTORY -> 0;
            case FILE -> 1;
            case SYMBOLIC_LINK -> 2;
        };
    }

    private static void pushChildren(ArrayDeque<Listed> pending, Caller caller, DirectoryHierarchy tree,
                                     int directory, int depth) {
        var children = new ArrayList<Listed>();
        for (DirectoryEntry entry : tree.entries(directory)) {
            children.add(listed(caller, tree, depth, entry.name(), tree.active(entry.child()), false));
        }
        children.sort(Comparator.comparingInt((Listed item) -> typeOrder(item.fcb())).thenComparing(Listed::name));
        // The stack pops the first sorted child first.
        for (Listed child : children.reversed()) pending.push(child);
    }

    /**
     * Removes a file, link or empty directory; with recursive also a nonempty directory. A final
     * segment containing * or ? is a case-sensitive glob over its parent (r+x). Every match and
     * every resource below it is checked before anything changes; then all removals commit once.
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

    private static Set<Integer> protectedIds(IdentityCatalog ids) {
        var result = new HashSet<>(Set.of(0, 1, 2));
        for (User u : ids.users) if (u != null) result.add(u.home());
        return result;
    }

    private static boolean isGlob(String name) {
        return name.indexOf('*') >= 0 || name.indexOf('?') >= 0;
    }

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

    /** * is zero or more characters and ? exactly one; everything else is literal. */
    static Pattern globPattern(String glob) {
        var regex = new StringBuilder();
        glob.codePoints().forEach(c -> {
            if (c == '*') regex.append(".*");
            else if (c == '?') regex.append('.');
            else regex.append(Pattern.quote(Character.toString(c)));
        });
        return Pattern.compile(regex.toString(), Pattern.DOTALL);
    }

    private static void collectPostorder(DirectoryHierarchy tree, User user, Removal root, boolean recursive,
                                         Set<Integer> protectedIds, InUse inUse, List<Removal> removals) {
        // Each frame is visited twice: first to push its children, then to emit it after them.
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
            // Removing the contents lists the directory (r+x) and changes its entries (w+x).
            user.require(resource, 7);
            for (DirectoryEntry child : children) pending.push(new Frame(new Removal(resource.id(), child), false));
        }
    }

    /**
     * Renames or moves a resource without overwriting. An existing destination directory receives
     * the source name. The FCB, its content, open handles and CWDs that reference it are preserved.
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
     * Returns the resource a destination names, or null when only its final component is missing.
     * A destination link is the existing resource itself, even when dangling.
     */
    private static Fcb existingDestination(DirectoryHierarchy tree, User user, int cwd, String destination) {
        try {
            return tree.resolveAuthorized(cwd, destination, NO_FOLLOW_FINAL_LINK, user).resource();
        } catch (DirectoryHierarchy.MissingEntry missing) {
            // Rethrows when an intermediate component is the one missing.
            tree.resolveAuthorized(cwd, destination, RESOLVE_PARENT, user);
            return null;
        }
    }

    /** Exact-name search below a directory; reads no file content and never follows links. */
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

    // ---- FS-F09 links and permissions ----------------------------------------------------

    /**
     * Creates a symbolic link that stores target exactly as given. A relative target is resolved
     * from the link's own directory. At creation it must name a regular file the caller can read.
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

    /** Sets the two-digit mode of the resource a path names, following a final link. Root or owner. */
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
     * Root-only owner change; a link is changed itself, never followed. With recursive every
     * resource below a directory changes too. Any protected resource rejects the whole operation.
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
     * Group change by root, or by the owner of every affected resource to one of the owner's own
     * groups (primary or users). Links are not followed. Only /, /root and /user keep a fixed group.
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

    /** The resource a path names (a link itself) and, when recursive, everything below it. */
    private static List<Fcb> affected(DirectoryHierarchy tree, User user, int cwd, String path, boolean recursive) {
        Fcb start = tree.resolveAuthorized(cwd, path, NO_FOLLOW_FINAL_LINK, user).resource();
        var result = new ArrayList<Fcb>();
        var pending = new ArrayDeque<Fcb>();
        pending.push(start);
        while (!pending.isEmpty()) {
            Fcb fcb = pending.pop();
            result.add(fcb);
            if (!recursive || fcb.type() != Fcb.Type.DIRECTORY) continue;
            // Enumerating a directory lists it (r) and traverses it (x).
            user.require(fcb, 5);
            for (DirectoryEntry entry : tree.entries(fcb.id())) pending.push(tree.active(entry.child()));
        }
        return result;
    }

    private static Fcb withAttributes(Fcb fcb, int mode, int owner, int group) {
        // Metadata-only change: the modification time records content changes only.
        return new Fcb(fcb.type(), mode, fcb.id(), owner, group, fcb.parent(), fcb.firstIndex(), fcb.size(),
                fcb.created(), fcb.modified());
    }

    /** Stages every FCB in one transaction and commits only if the result still mounts. */
    private void commitAttributes(List<Fcb> updated) throws IOException {
        try (var tx = storage.begin()) {
            for (Fcb fcb : updated) tx.record(fcb.id(), fcb);
            tx.identities().validate(tx.hierarchy());
            tx.commit();
        }
    }

    private static User userNamed(IdentityCatalog ids, String name) {
        for (User u : ids.users) if (u != null && u.name().equals(name)) return u;
        throw new DirectoryHierarchy.MissingEntry();
    }

    private static Group groupNamed(IdentityCatalog ids, String name) {
        for (Group g : ids.groups) if (g != null && g.name().equals(name)) return g;
        throw new DirectoryHierarchy.MissingEntry();
    }

    @Override public void close() throws IOException { storage.close(); }
}
