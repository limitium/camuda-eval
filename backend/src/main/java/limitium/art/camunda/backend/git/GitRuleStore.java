package limitium.art.camunda.backend.git;

import limitium.art.camunda.backend.config.GitProperties;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheBuilder;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The rule repository: one shared repository (where every line, version and space lives), one checkout
 * per work space, and the one way to the remote. This class is the front door; the work is done by
 * its parts:
 *
 * <ul>
 *   <li>{@link SharedRepository} — the shared repository, opened once; the locks; the local
 *       compare-and-swap every ref move goes through;</li>
 *   <li>{@link RemoteGateway} — every fetch, update and removal on the remote, each a
 *       compare-and-swap there; removals still to make; what the last exchange agreed;</li>
 *   <li>{@link WorkSpaces} — creating, opening, committing, pulling, refreshing and deleting spaces;</li>
 *   <li>{@link HistoryReader} — everything read from history: baselines, the graph, commits, files.</li>
 * </ul>
 *
 * <p>A checkout per working space is what lets several people edit at once without a branch switch
 * ever moving files under an open editor. Nothing here switches branches on an existing checkout —
 * a new working space gets its own worktree and keeps it until it is deleted. Reads at a revision go
 * through {@link TreeWalk}, never through a checkout, for the same reason.
 *
 * <p>Locking, always taken in this order and never the other way round:
 * <pre>
 *   sync round     one exchange with the remote at a time (RemoteSync)
 *   lifecycle      one landing or release at a time on this instance; before refLock or a space lock
 *   refLock        server-wide: creating, deleting, restoring spaces; tidying; moving shared refs
 *   space lock     per space, read/write: saves and reads take it shared, so many can edit a space at
 *                  once; committing, deleting, tidying and restoring take it exclusively
 *   file lock      per file (VersionedFiles): the version check and the write of one file
 *   remoteLock     talking to the remote (fetch, push); a leaf — nothing else is taken while it is held
 * </pre>
 * A thread holding a space lock never takes refLock; that ordering is what keeps this deadlock-free.
 * Between instances nothing is locked: they meet only in the remote repository, where every push is a
 * compare-and-swap against the value it replaces (never forced blindly), and a refused one is
 * reported, not retried blindly.
 */
public class GitRuleStore implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(GitRuleStore.class);

    /** Where a space's baseline travels between instances: a blob under this ref, per branch. */
    static final String SPACE_META = "refs/space-meta/";

    private final GitProperties properties;
    private final Path workRoot;
    private final SharedRepository shared;
    private final RemoteGateway gateway;
    private final WorkSpaces spaces;
    private final HistoryReader history;
    /** Guards cloning the shared repository: once at start, and again at every exchange until it worked. */
    private final Object connecting = new Object();
    /** Legacy folders to import once the shared repository exists: remembered while it could not be cloned. */
    private volatile Path[] deferredImport;

    /** This instance's name (its environment). A space belongs to the instance that created it. */
    private volatile String instance = "";

    /**
     * A save that did not happen. A space has one git branch, on the remote: the single place it is
     * written. A save moves that branch by compare-and-swap; if it moved first (saved on another
     * instance, or by a colleague here) or cannot be reached, the commit is undone and the changes
     * stay in the checkout, unsaved.
     */
    public static final class NotSaved extends RuntimeException {
        /** BEHIND or REMOTE_UNREACHABLE; UNDO_FAILED in the rare case a refused save could not be put back here. */
        public final String code;

        public NotSaved(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** A space that does not exist (any more): reported as such, never silently recreated. */
    public static final class NoSuchSpace extends RuntimeException {
        public NoSuchSpace(String branch) {
            super("no such working set: " + branch);
        }
    }

    /**
     * A version committed in the space but not yet in the shared repository, so nobody else can see it.
     * Saves are all-or-nothing now ({@link NotSaved}); this stays for callers that still name it.
     */
    public static final class NotShared extends RuntimeException {
        public final String commit;

        public NotShared(String commit, String reason) {
            super("the commit was made in this space but could not be shared: " + reason
                    + ". It is kept, and committing again shares it.");
            this.commit = commit;
        }
    }

    public interface SpaceAction<T> {
        T run() throws IOException, GitAPIException;
    }

    public GitRuleStore(GitProperties properties, Path workRoot) {
        this.properties = properties;
        this.workRoot = workRoot;
        this.shared = new SharedRepository(properties, workRoot.resolve("main"));
        this.gateway = new RemoteGateway(shared, properties);
        this.spaces = new WorkSpaces(this, shared, gateway, properties);
        this.history = new HistoryReader(this, shared, properties);
    }

    /** Closes the shared repository; called when the application stops. */
    @Override
    public void close() {
        shared.close();
    }

    public Path workRoot() {
        return workRoot;
    }

    /** The checkout holding the integration line; also the source every working space is cut from. */
    public Path mainCheckout() {
        return shared.dir();
    }

    /** A space's own checkout: always a folder directly under the work root, whatever the id says. */
    public Path checkoutOf(WorkspaceId id) {
        Path root = workRoot.toAbsolutePath().normalize();
        Path checkout = root.resolve(id.checkoutDir()).normalize();
        if (!root.equals(checkout.getParent())) {
            throw new IllegalArgumentException("not a work space folder: " + id.checkoutDir());
        }
        return workRoot.resolve(id.checkoutDir());
    }

    // --- the parts, for the rest of the package --------------------------------------------------------

    SharedRepository shared() {
        return shared;
    }

    RemoteGateway gateway() {
        return gateway;
    }

    /** The shared repository, open for as long as the application runs: never close it. */
    Repository repository() throws IOException {
        return shared.repository();
    }

    GitProperties properties() {
        return properties;
    }

    /** The lock every ref-moving operation holds; cleanup takes it for its whole transaction. */
    ReentrantLock lock() {
        return shared.refLock;
    }

    ReentrantLock lifecycleLock() {
        return shared.lifecycleLock;
    }

    ReentrantLock remoteLock() {
        return shared.remoteLock;
    }

    java.util.concurrent.locks.ReentrantReadWriteLock spaceLock(WorkspaceId id) {
        return spaces.lock(id);
    }

    void clearNotSent(String ref) {
        gateway.clearNotSent(ref);
    }

    void markNotSent(String ref, String reason) {
        gateway.markNotSent(ref, reason);
    }

    static boolean isAncestor(Repository repository, ObjectId ancestor, ObjectId of) throws IOException {
        return SharedRepository.isAncestor(repository, ancestor, of);
    }

    /** Who a commit made here names as its committer: the instance it was saved on, so "saved on stg" can be shown. */
    PersonIdent committer(PersonIdent author) {
        return instance.isEmpty() ? author : new PersonIdent(instance, instance + "@instance");
    }

    static void deleteRecursively(Path path) throws IOException {
        try (var stream = Files.walk(path)) {
            for (Path entry : stream.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(entry);
            }
        }
    }

    // --- lifecycle ---------------------------------------------------------------------------

    /**
     * Brings the shared repository into existence: clone it, or initialise an empty one when no remote
     * is configured. Never fails startup on a network problem — a repository that cannot be reached
     * is a degraded editor, not a dead one.
     *
     * <p>With a remote configured, nothing is ever made up locally: a main seeded here would share no
     * history with the remote's, and once the remote is reachable every landing into it would be
     * refused. Until the clone works this instance is not connected, and every exchange tries again.
     */
    public void initialise() throws IOException, GitAPIException {
        Files.createDirectories(workRoot);
        if (shared.exists()) {
            return;
        }
        if (properties.hasRemote()) {
            connect();
            return;
        }
        Path main = mainCheckout();
        Files.createDirectories(main);
        try (Git git = Git.init()
                .setDirectory(main.toFile())
                .setInitialBranch(properties.getMainBranch())
                .call()) {
            seed(git, main);
        }
    }

    /**
     * Clones the shared repository if this instance has none yet. True when it has one now; never
     * throws — a failure is logged and the next exchange tries again. Only a clone of an empty remote
     * is seeded: the first instance to meet it makes the first commit, and the exchange sends it.
     */
    boolean connect() {
        if (shared.exists()) {
            return true;
        }
        if (!properties.hasRemote()) {
            return false;
        }
        synchronized (connecting) {
            if (shared.exists()) {
                return true;
            }
            Path main = mainCheckout();
            // Cloned beside its place and moved in whole: a clone cut short never passes for a repository.
            Path incoming = workRoot.resolve("main.cloning");
            try {
                Files.createDirectories(workRoot);
                if (Files.exists(incoming)) {
                    deleteRecursively(incoming);
                }
                try (Git cloned = Git.cloneRepository()
                        .setURI(properties.getRemoteUrl())
                        .setDirectory(incoming.toFile())
                        .setBranch(properties.getMainBranch())
                        .setCredentialsProvider(shared.credentials())
                        .setTimeout(properties.getRemoteTimeoutSeconds())
                        .call()) {
                    if (cloned.getRepository().resolve(Constants.HEAD) == null) {
                        seed(cloned, incoming);
                    }
                }
                if (Files.exists(main)) {
                    deleteRecursively(main); // a leftover folder, never a repository: that was checked above
                }
                try {
                    Files.move(incoming, main, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(incoming, main);
                }
                log.info("cloned {}", RemoteUrls.withoutCredentials(properties.getRemoteUrl()));
            } catch (GitAPIException | IOException | RuntimeException e) {
                log.warn("could not clone {}: {}. Not connected; the next exchange tries again.",
                        RemoteUrls.withoutCredentials(properties.getRemoteUrl()), RemoteUrls.withoutCredentials(e.getMessage()));
                try {
                    if (Files.exists(incoming)) {
                        deleteRecursively(incoming);
                    }
                } catch (IOException ignored) {
                    // the next attempt clears it first
                }
                return false;
            }
        }
        Path[] legacy = deferredImport;
        if (legacy != null) {
            deferredImport = null;
            try {
                importLegacy(legacy[0], legacy[1]);
            } catch (Exception e) {
                log.warn("could not import existing rule files: {}", e.getMessage());
            }
        }
        return true;
    }

    private void seed(Git git, Path main) throws IOException, GitAPIException {
        // An empty clone points HEAD at whatever the client defaults to; the first commit must be main.
        git.getRepository().updateRef(Constants.HEAD).link(Constants.R_HEADS + properties.getMainBranch());
        // Git does not track empty directories, so without a placeholder these would be absent
        // from the tree and every clone would arrive without them.
        Files.createDirectories(main.resolve("dmn"));
        Files.createDirectories(main.resolve("yaml"));
        Files.writeString(main.resolve("dmn/.gitkeep"), "");
        Files.writeString(main.resolve("yaml/.gitkeep"), "");
        // Runs live outside the repository, but a stray copy must never enter history.
        Files.writeString(main.resolve(".gitignore"), "runs/\n");
        git.add().addFilepattern(".").call();
        PersonIdent ident = new PersonIdent(properties.getAuthorName(), properties.getAuthorEmail());
        git.commit().setMessage("initialise rule repository").setAuthor(ident).setCommitter(committer(ident)).call();
    }

    /**
     * Copies pre-existing flat files into main on first start: decided from main itself (the files at
     * its newest commit, never a working tree, which may be stale), and made as one commit on top of
     * it, moved by compare-and-swap here and on the remote together. Without a shared repository yet
     * (the remote could not be cloned) it happens once the clone works.
     *
     * <p>Copy, never move: an upgrade that silently relocates someone's files looks exactly like an
     * upgrade that lost them.
     */
    public int importLegacy(Path legacyDmnDir, Path legacyYamlDir) throws IOException, GitAPIException {
        if (!shared.exists()) {
            deferredImport = new Path[]{legacyDmnDir, legacyYamlDir};
            return 0;
        }
        Repository repository = shared.repository();
        String mainRef = Constants.R_HEADS + properties.getMainBranch();
        ObjectId main = shared.ref(mainRef);
        if (main == null || holdsRuleFiles(repository, main)) {
            return 0;
        }
        Map<String, byte[]> files = new TreeMap<>();
        read(legacyDmnDir, "dmn/", files);
        read(legacyYamlDir, "yaml/", files);
        if (files.isEmpty()) {
            return 0;
        }
        ObjectId commit;
        try (ObjectInserter inserter = repository.newObjectInserter(); RevWalk walk = new RevWalk(repository)) {
            DirCache index = DirCache.newInCore();
            DirCacheBuilder builder = index.builder();
            try (TreeWalk tree = new TreeWalk(repository)) {
                tree.addTree(walk.parseCommit(main).getTree());
                tree.setRecursive(true);
                while (tree.next()) {
                    if (files.containsKey(tree.getPathString())) {
                        continue;
                    }
                    DirCacheEntry entry = new DirCacheEntry(tree.getPathString());
                    entry.setFileMode(tree.getFileMode(0));
                    entry.setObjectId(tree.getObjectId(0));
                    builder.add(entry);
                }
            }
            for (Map.Entry<String, byte[]> file : files.entrySet()) {
                DirCacheEntry entry = new DirCacheEntry(file.getKey());
                entry.setFileMode(FileMode.REGULAR_FILE);
                entry.setObjectId(inserter.insert(Constants.OBJ_BLOB, file.getValue()));
                builder.add(entry);
            }
            builder.finish();
            PersonIdent ident = new PersonIdent(properties.getAuthorName(), properties.getAuthorEmail());
            CommitBuilder made = new CommitBuilder();
            made.setTreeId(index.writeTree(inserter));
            made.setParentId(main);
            made.setAuthor(ident);
            made.setCommitter(committer(ident));
            made.setMessage("import existing rule files");
            commit = inserter.insert(made);
            inserter.flush();
        }
        try {
            RefTransaction.apply(this, Collections.singletonList(new RefTransaction.Move(mainRef, main, commit)));
        } catch (RefTransaction.Refused e) {
            log.warn("could not import existing rule files yet: {}; the next start tries again", e.getMessage());
            return 0;
        }
        log.info("imported {} existing rule files into the repository", files.size());
        return files.size();
    }

    /** Placeholders like .gitkeep are not content; counting them would skip the import. */
    private static boolean holdsRuleFiles(Repository repository, ObjectId commit) throws IOException {
        try (RevWalk walk = new RevWalk(repository);
             TreeWalk tree = TreeWalk.forPath(repository, "dmn", walk.parseCommit(commit).getTree())) {
            if (tree == null || !tree.isSubtree()) {
                return false;
            }
            tree.enterSubtree();
            while (tree.next()) {
                if (!tree.isSubtree() && !tree.getNameString().startsWith(".")) {
                    return true;
                }
            }
            return false;
        }
    }

    private static void read(Path from, String prefix, Map<String, byte[]> into) throws IOException {
        if (from == null || Files.notExists(from)) {
            return;
        }
        try (var stream = Files.list(from)) {
            for (Path source : stream.toList()) {
                if (Files.isRegularFile(source)) {
                    into.put(prefix + source.getFileName(), Files.readAllBytes(source));
                }
            }
        }
    }

    // --- working spaces ----------------------------------------------------------------------

    /** Runs an edit (a save, a read) in a space, shared with other edits, excluded from commits and deletion. */
    public <T> T editing(WorkspaceId id, SpaceAction<T> action) throws IOException, GitAPIException {
        return spaces.editing(id, action);
    }

    public List<Workspace> workspaces() throws IOException, GitAPIException {
        return spaces.all();
    }

    /** One space as {@link #workspaces()} lists it, without looking at any other; {@link NoSuchSpace} when it has no checkout here. */
    public Workspace describe(WorkspaceId id) throws IOException, GitAPIException {
        return spaces.describe(id);
    }

    /**
     * Creates the branch and its own checkout. The baseline decides the kind and the line this will
     * land on, so it is recorded at creation — in the checkout and in the shared repository — rather
     * than inferred later.
     */
    public Workspace createWorkspace(WorkspaceId id, String baseline, String targetLine)
            throws IOException, GitAPIException {
        return createWorkspace(id, baseline, baseline, targetLine);
    }

    /**
     * @param startPoint what the branch starts from (a line, version or another space, at its newest commit)
     * @param baseline   what it is recorded as built on (decides, for a fix, which line it recreates)
     */
    public Workspace createWorkspace(WorkspaceId id, String startPoint, String baseline, String targetLine)
            throws IOException, GitAPIException {
        return spaces.create(id, startPoint, baseline, targetLine);
    }

    /** Deletes a space: here at once, and on the remote while it still holds what was deleted. */
    public void deleteWorkspace(WorkspaceId id) throws IOException, GitAPIException {
        spaces.delete(id);
    }

    /**
     * Saves a version: commits the space's rule files and moves its branch to the commit, here and on
     * the remote together, exclusively — no save, other commit, deletion or tidy-up of this space can
     * interleave. Refused whole ({@link NotSaved}) when the branch moved first or the remote cannot be
     * reached; the changes then stay in the checkout, uncommitted.
     */
    public String commit(WorkspaceId id, String message, String author)
            throws IOException, GitAPIException {
        return spaces.commit(id, message, author);
    }

    /** The instance a version was saved on, read from its committer; null when unknown. */
    public static String savedOn(RevCommit commit) {
        PersonIdent committer = commit.getCommitterIdent();
        return committer != null && committer.getEmailAddress() != null && committer.getEmailAddress().endsWith("@instance")
                ? committer.getName() : null;
    }

    /** Every branch whose newest version has not reached the remote, with why. */
    public Map<String, String> notSentAll() {
        Map<String, String> all = new TreeMap<>();
        for (Map.Entry<String, String> e : gateway.notSentAll().entrySet()) {
            all.put(HistoryReader.shortName(e.getKey()), e.getValue());
        }
        return all;
    }

    /** Why a space's newest version has not reached other instances yet, or null when it has (or there is no remote). */
    public String notSentReason(WorkspaceId id) {
        return gateway.notSentReason(Constants.R_HEADS + id.branch());
    }

    /** The space's branch as everyone else sees it: its tip in the shared repository. */
    public String sharedHead(WorkspaceId id) throws IOException {
        ObjectId head = shared.ref(Constants.R_HEADS + id.branch());
        return head == null ? null : head.getName();
    }

    /** Uncommitted rule files in the checkout: the same ones {@link #changes} lists and a commit takes. */
    public boolean isDirty(WorkspaceId id) throws IOException, GitAPIException {
        return spaces.isDirty(id);
    }

    /** Unsaved edits, or a version committed in the checkout that is not on the space's branch. */
    boolean holdsUnsharedWork(WorkspaceId id) throws IOException, GitAPIException {
        return spaces.holdsUnsharedWork(id);
    }

    boolean holdsUnsharedWork(WorkspaceId id, Workspace described) throws IOException {
        return spaces.holdsUnsharedWork(id, described);
    }

    /** Removes a space on this instance only (see {@link WorkSpaces#removeHere}); the caller holds refLock and its lock. */
    Map<String, ObjectId> removeSpaceHere(WorkspaceId id, ObjectId expectedHead) throws IOException {
        return spaces.removeHere(id, expectedHead);
    }

    boolean hasCheckout(WorkspaceId id) {
        return spaces.exists(id);
    }

    boolean hasBaselineMarker(WorkspaceId id) {
        return spaces.hasBaselineMarker(id);
    }

    // --- what a new working space can be built on -------------------------------------------

    /** A starting point for new work: the integration line, a release line, or a shipped version. */
    public static final class Baseline {
        public final String ref;
        public final String kind;      // MAIN | LINE | VERSION
        public final String line;      // the line a version belongs to, else null
        public final String when;
        public final String message;
        public final String sha;
        /**
         * Where this was cut from the newest work, read along first parents: a carried-forward fix
         * merges a line back into main, so the plain merge base would be the line's own tip.
         * Null for main itself.
         */
        public final String forkSha;
        public final String forkWhen;
        /** For a line: every time its work was carried forward into another line or main. */
        public final List<Carry> carried;

        Baseline(String ref, String kind, String line, String when, String message, String sha,
                 RevCommit fork, List<Carry> carried) {
            this.ref = ref;
            this.kind = kind;
            this.line = line;
            this.when = when;
            this.message = message;
            this.sha = sha;
            this.forkSha = fork == null ? null : fork.getName();
            this.forkWhen = fork == null ? null : time(fork);
            this.carried = carried;
        }
    }

    public static final class Carry {
        public final String into;
        public final String sha;
        public final String when;
        /** The commit of this line that was carried. */
        public final String fromSha;

        Carry(String into, String sha, String when, String fromSha) {
            this.into = into;
            this.sha = sha;
            this.when = when;
            this.fromSha = fromSha;
        }
    }

    /** One commit of the shared history, placed on the lane of the line whose own work it is. */
    public static final class HistoryCommit {
        public final String sha;
        public final String shortSha;
        public final List<String> parents;
        public final String message;
        public final String author;
        public final String when;
        /** main, or the release line whose own history this is. */
        public final String lane;
        /** Lines whose newest commit this is. */
        public final List<String> tips;
        /** Version tags on this commit, with their release notes. */
        public final List<Map<String, String>> versions;

        HistoryCommit(RevCommit commit, String lane, List<String> tips, List<Map<String, String>> versions) {
            this.sha = commit.getName();
            this.shortSha = commit.getName().substring(0, 7);
            List<String> parentIds = new ArrayList<>();
            for (RevCommit parent : commit.getParents()) {
                parentIds.add(parent.getName());
            }
            this.parents = parentIds;
            this.message = commit.getShortMessage();
            this.author = commit.getAuthorIdent().getName();
            this.when = time(commit);
            this.lane = lane;
            this.tips = tips;
            this.versions = versions;
        }
    }

    /** A lane of the history graph: the newest work, a release line, a space, or landed work. */
    public static final class HistoryLane {
        public final String id;
        public final String kind;      // MAIN | LINE | SPACE | LANDED
        /** For a space or landed work: whose it was and what it was called, read off its branch name. */
        public final String owner;
        public final String name;
        /** feature | hotfix, for a space or landed work whose branch name says so. */
        public final String work;
        /** For a space: the line it will land in, when known. */
        public final String target;

        HistoryLane(String id, String kind, String owner, String name, String work) {
            this(id, kind, owner, name, work, null);
        }

        HistoryLane(String id, String kind, String owner, String name, String work, String target) {
            this.id = id;
            this.kind = kind;
            this.owner = owner;
            this.name = name;
            this.work = work;
            this.target = target;
        }
    }

    /** Every release line in brief, window or not: what a finder needs to reach an old version. */
    public static final class LineSummary {
        public final String id;
        /** False once the line is closed and only its versions remain. */
        public final boolean open;
        public final String tipWhen;
        public final List<Map<String, String>> versions;
        public final int openSpaces;

        LineSummary(String id, boolean open, String tipWhen, List<Map<String, String>> versions, int openSpaces) {
            this.id = id;
            this.open = open;
            this.tipWhen = tipWhen;
            this.versions = versions;
            this.openSpaces = openSpaces;
        }
    }

    public static final class History {
        public final List<HistoryLane> lanes;
        public final List<HistoryCommit> commits;
        public final List<LineSummary> lines;
        /** The window shown: commits from this time on, and whether anything older exists. */
        public final String from;
        public final boolean earlier;
        public final int keepReleaseLines;

        History(List<HistoryLane> lanes, List<HistoryCommit> commits, List<LineSummary> lines,
                String from, boolean earlier, int keepReleaseLines) {
            this.lanes = lanes;
            this.commits = commits;
            this.lines = lines;
            this.from = from;
            this.earlier = earlier;
            this.keepReleaseLines = keepReleaseLines;
        }
    }

    /** A commit as anyone can open it: what it is, who made it, what names it, and its domains. */
    public static final class CommitInfo {
        public String sha;
        public String shortSha;
        public String message;
        public String author;
        public String when;
        public List<String> parents = new ArrayList<>();
        /** Versions tagged on it. */
        public List<String> versions = new ArrayList<>();
        /** Branches (lines, spaces) whose newest commit it is. */
        public List<String> tips = new ArrayList<>();
        public List<String> domains = new ArrayList<>();
        /** The instance it was saved on, when it was a save. */
        public String savedOn;
        /** What it changed against its first parent (for a landing: everything that landed), per domain. */
        public List<DomainChange> changes = new ArrayList<>();
    }

    /** One domain's change in a commit, in words a person reads: rules, columns, test cases. */
    public static final class DomainChange {
        public String domain;
        /** ADDED, REMOVED or CHANGED. */
        public String kind;
        public int rulesAdded;
        public int rulesRemoved;
        public int rulesChanged;
        public int columnsChanged;
        public int tablesAdded;
        public int tablesRemoved;
        public boolean hitPolicyChanged;
        public boolean tableChanged;
        public int casesBefore;
        public int casesAfter;
        public boolean testsChanged;
    }

    /** Main, every release line, and every version tag, each placed in the history it belongs to. */
    public List<Baseline> baselines() throws IOException, GitAPIException {
        return history.baselines();
    }

    /**
     * The history of main, every release line and every open space, newest first, limited to commits
     * of the last {@code days} days (0: no limit); the newest commit of main and of every open space
     * is always included. Each commit sits on the lane of the work it belongs to: main's own history is
     * main's; what a line or a space did after it was cut is its own; and the commits of work that has
     * since landed (its branch gone) get a lane of their own, named from the landing commit, instead of
     * being mistaken for main's.
     */
    public History history(int limit, int days) throws IOException, GitAPIException {
        return history.history(limit, days);
    }

    /**
     * Rule files in a working space that differ from its last saved version, as paths relative to the
     * checkout, with what happened to each.
     */
    public Map<String, String> changes(WorkspaceId id) throws IOException, GitAPIException {
        return spaces.changes(id);
    }

    // --- reading at a revision ---------------------------------------------------------------

    /** Reads a path at any revision without touching a working tree. */
    public byte[] readAt(String revision, String path) throws IOException {
        return history.readAt(revision, path);
    }

    /** The newest commit two revisions share — where a work space left the branch it merges into. */
    public String mergeBase(String a, String b) throws IOException {
        return history.mergeBase(a, b);
    }

    /** The release branch a tag was made on, as its annotation records it (an older tag: by its numbers). */
    public String releaseBranchOf(String tag) throws IOException {
        return history.releaseBranchOf(tag);
    }

    /** The commit a revision names, or null. */
    public String resolve(String revision) throws IOException {
        return history.resolve(revision);
    }

    /** File names directly under a directory at a revision, e.g. the rule files of a release. */
    public List<String> filesAt(String revision, String dir) throws IOException {
        return history.filesAt(revision, dir);
    }

    /** Describes any revision — a sha, a version, a branch — or null when there is no such commit. */
    public CommitInfo commitInfo(String revision) throws IOException {
        return history.commitInfo(revision);
    }

    /** The baseline and target line of a space, readable by other packages. */
    public String[] baselineOfSpace(WorkspaceId id) throws IOException {
        return baselineOf(id);
    }

    public boolean hasCommit(String sha) throws IOException {
        return history.hasCommit(sha);
    }

    // --- between instances --------------------------------------------------------------------

    public void setInstance(String instance) {
        this.instance = instance == null ? "" : instance;
    }

    public String instance() {
        return instance;
    }

    String[] readSpaceMeta(WorkspaceId id) throws IOException {
        return shared.readSpaceMeta(id);
    }

    /** Spaces with no checkout on this instance (made or last worked on elsewhere): each can be continued here. */
    public List<Map<String, String>> spacesElsewhere() throws IOException, GitAPIException {
        return history.spacesElsewhere();
    }

    /**
     * Gives a space an own checkout on this instance, from its branch — to continue there what was
     * started elsewhere. The branch stays the one place it is written.
     */
    public Workspace openWorkspace(WorkspaceId id) throws IOException, GitAPIException {
        return spaces.open(id);
    }

    /** Starting points for a new space: the newest work, release lines (newest first), and every space. */
    public List<Map<String, Object>> bases() throws IOException, GitAPIException {
        return history.bases();
    }

    /**
     * The merge of this space's newest commit, if it has been merged: the commit on its line that
     * says "Merge <branch> into <line>" (or "Land <branch> into <line>", as older merges say) and holds
     * the space's head. Null when not merged (or merged, then committed again).
     */
    public Map<String, String> landing(WorkspaceId id, String targetLine) throws IOException {
        return history.landing(id, targetLine);
    }

    /** The saved version (the branch) and whether this checkout matches it, has unsaved changes, or is behind. */
    public Map<String, Object> savedState(WorkspaceId id) throws IOException, GitAPIException {
        return spaces.savedState(id);
    }

    /** The checkout's files under dmn/ and yaml/, as they are on disk now (saved or not). */
    public Map<String, byte[]> workingFiles(WorkspaceId id) throws IOException {
        return spaces.workingFiles(id);
    }

    /**
     * Refreshes a checkout that has unsaved changes onto the newer saved version: the checkout moves
     * to it and the merged files are written over it, still unsaved. Refused if anything changed since
     * the merge was computed.
     */
    public void refreshWith(WorkspaceId id, String expectedHead, Map<String, byte[]> expectedFiles, String to,
                            Map<String, byte[]> result) throws IOException, GitAPIException {
        spaces.refreshWith(id, expectedHead, expectedFiles, to, result);
    }

    /**
     * Moves a space to a version made for it (a pull), here and on the remote together, then its
     * checkout with it — only when the checkout holds nothing unsaved and is where the merge was
     * computed from.
     *
     * @throws IllegalStateException the space moved meanwhile
     * @throws NotSaved              the remote could not be reached; nothing moved
     */
    public void advanceSpace(WorkspaceId id, String expectedHead, String to) throws IOException, GitAPIException {
        spaces.advance(id, expectedHead, to);
    }

    /**
     * Brings a space's checkout up to its branch after another instance moved it: only when the
     * checkout holds nothing of its own, so nothing is lost. Returns false when it had to be left behind.
     */
    boolean refreshCheckout(WorkspaceId id) throws IOException, GitAPIException {
        return spaces.refreshCheckout(id);
    }

    /** Last time anything in a space was touched: its newest saved version or an unsaved edit. */
    Instant lastActivity(WorkspaceId id, String headWhen) throws IOException {
        return spaces.lastActivity(id, headWhen);
    }

    /** Recreates a space from an archived commit: its branch, its own checkout and its baseline record. */
    public Workspace restoreWorkspace(WorkspaceId id, String sha, String baseline, String targetLine)
            throws IOException, GitAPIException {
        return spaces.restore(id, sha, baseline, targetLine);
    }

    /** The baseline and target line a space was created with, as recorded at creation. */
    String[] baselineOf(WorkspaceId id) throws IOException {
        return spaces.baselineOf(id);
    }

    private static String time(RevCommit commit) {
        return HistoryReader.time(commit);
    }
}
