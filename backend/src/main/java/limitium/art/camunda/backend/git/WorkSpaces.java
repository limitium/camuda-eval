package limitium.art.camunda.backend.git;

import limitium.art.camunda.backend.config.GitProperties;
import org.eclipse.jgit.api.CreateBranchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.errors.RepositoryNotFoundException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.RefSpec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Work spaces: one branch each, in the shared repository (the one place it is written), and one
 * checkout each on the instance working in it. Creating, opening, deleting, restoring, committing,
 * pulling and refreshing, each under the locks that keep a save from interleaving with any of them.
 *
 * <p>Locks, always taken in this order: refLock (server-wide), then a space's lock, then remoteLock.
 * A thread holding a space lock never takes refLock. Network calls that are best effort — sending a
 * new space, removing a deleted one — are decided under the locks and made after they are released.
 */
final class WorkSpaces {

    private final GitRuleStore store;
    private final SharedRepository shared;
    private final RemoteGateway gateway;
    private final GitProperties properties;
    private final ConcurrentHashMap<String, ReentrantReadWriteLock> locks = new ConcurrentHashMap<>();

    WorkSpaces(GitRuleStore store, SharedRepository shared, RemoteGateway gateway, GitProperties properties) {
        this.store = store;
        this.shared = shared;
        this.gateway = gateway;
        this.properties = properties;
    }

    // --- locks ---------------------------------------------------------------------------------------

    ReentrantReadWriteLock lock(WorkspaceId id) {
        return locks.computeIfAbsent(id.checkoutDir(), k -> new ReentrantReadWriteLock());
    }

    <T> T editing(WorkspaceId id, GitRuleStore.SpaceAction<T> action) throws IOException, GitAPIException {
        Lock lock = lock(id).readLock();
        lock.lock();
        try {
            requireSpace(id);
            return action.run();
        } finally {
            lock.unlock();
        }
    }

    boolean exists(WorkspaceId id) {
        return Files.exists(store.checkoutOf(id).resolve(Constants.DOT_GIT));
    }

    void requireSpace(WorkspaceId id) {
        if (!exists(id)) {
            throw new GitRuleStore.NoSuchSpace(id.branch());
        }
    }

    // --- listing and describing ------------------------------------------------------------------

    List<Workspace> all() throws IOException, GitAPIException {
        List<Workspace> result = new ArrayList<>();
        for (Ref ref : Git.wrap(shared.repository()).branchList().call()) {
            WorkspaceId id = WorkspaceId.parse(HistoryReader.shortName(ref.getName()));
            if (id == null || !exists(id)) {
                continue;
            }
            try {
                result.add(describe(id));
            } catch (GitRuleStore.NoSuchSpace | RepositoryNotFoundException e) {
                // removed while being listed: not one any more
            }
        }
        result.sort(Comparator.comparing((Workspace w) -> w.lastModifiedAt == null ? "" : w.lastModifiedAt).reversed());
        return result;
    }

    /** One space as the API reports it; {@link GitRuleStore.NoSuchSpace} when it has no checkout here. */
    Workspace describe(WorkspaceId id) throws IOException, GitAPIException {
        requireSpace(id);
        Path checkout = store.checkoutOf(id);
        String baseline = "";
        String targetLine = properties.getMainBranch();
        Path marker = baselineMarker(checkout);
        if (Files.exists(marker)) {
            List<String> lines = Files.readAllLines(marker);
            baseline = lines.isEmpty() ? "" : lines.get(0);
            targetLine = lines.size() > 1 ? lines.get(1) : targetLine;
        }
        try (Git git = Git.open(checkout.toFile())) {
            Repository repository = git.getRepository();
            ObjectId head = repository.resolve(Constants.HEAD);
            String sha = head == null ? null : head.getName();
            String message = null;
            String by = null;
            String at = null;
            if (head != null) {
                try (RevWalk walk = new RevWalk(repository)) {
                    RevCommit commit = walk.parseCommit(head);
                    message = commit.getShortMessage();
                    by = commit.getAuthorIdent().getName();
                    at = Instant.ofEpochSecond(commit.getCommitTime()).toString();
                }
            }
            boolean dirty = !ruleChanges(git.status().call()).isEmpty();
            int[] aheadBehind = aheadBehind(id.branch(), targetLine, baseline);
            return new Workspace(id.branch(), id.kind.name(), id.owner, id.name, baseline, targetLine,
                    sha, message, by, at, dirty, aheadBehind[0], aheadBehind[1]);
        }
    }

    /**
     * Saved versions this branch has that its line does not, and the reverse. Read from the shared
     * repository, where both refs live; a line that does not exist yet (a hotfix line still to be
     * recreated from its tag) counts from the baseline instead.
     */
    private int[] aheadBehind(String branch, String line, String baseline) throws IOException {
        Repository repository = shared.repository();
        ObjectId ours = repository.resolve(Constants.R_HEADS + branch);
        ObjectId theirs = repository.resolve(Constants.R_HEADS + line);
        if (theirs == null && baseline != null && !baseline.isEmpty()) {
            theirs = repository.resolve(baseline + "^{commit}");
        }
        if (ours == null || theirs == null) {
            return new int[]{0, 0};
        }
        return new int[]{count(repository, ours, theirs), count(repository, theirs, ours)};
    }

    private static int count(Repository repository, ObjectId from, ObjectId excluding) throws IOException {
        try (RevWalk walk = new RevWalk(repository)) {
            walk.markStart(walk.parseCommit(from));
            walk.markUninteresting(walk.parseCommit(excluding));
            int n = 0;
            for (RevCommit ignored : walk) {
                n++;
            }
            return n;
        }
    }

    // --- what a checkout holds --------------------------------------------------------------------

    /** Rule files that differ from the checkout's last commit, with what happened to each. */
    static Map<String, String> ruleChanges(Status status) {
        Map<String, String> changes = new TreeMap<>();
        status.getModified().forEach(p -> changes.put(p, "CHANGED"));
        status.getChanged().forEach(p -> changes.put(p, "CHANGED"));
        status.getAdded().forEach(p -> changes.put(p, "ADDED"));
        status.getUntracked().forEach(p -> changes.put(p, "ADDED"));
        status.getMissing().forEach(p -> changes.put(p, "REMOVED"));
        status.getRemoved().forEach(p -> changes.put(p, "REMOVED"));
        changes.keySet().removeIf(p -> !RuleFiles.isRuleFile(p));
        return changes;
    }

    Map<String, String> changes(WorkspaceId id) throws IOException, GitAPIException {
        try (Git git = Git.open(store.checkoutOf(id).toFile())) {
            return ruleChanges(git.status().call());
        }
    }

    boolean isDirty(WorkspaceId id) throws IOException, GitAPIException {
        return !changes(id).isEmpty();
    }

    /**
     * Whether the checkout holds anything its branch does not: unsaved edits, or a version committed
     * here that never reached the branch (its HEAD is not on it). Such a space is never removed on
     * anyone's word but its owner's.
     */
    boolean holdsUnsharedWork(WorkspaceId id) throws IOException, GitAPIException {
        if (!exists(id)) {
            return false;
        }
        try (Git git = Git.open(store.checkoutOf(id).toFile())) {
            if (!ruleChanges(git.status().call()).isEmpty()) {
                return true;
            }
            ObjectId head = git.getRepository().resolve(Constants.HEAD);
            return head != null && !onBranch(id, head);
        }
    }

    /** {@link #holdsUnsharedWork(WorkspaceId)} for a space just described, without looking at its files again. */
    boolean holdsUnsharedWork(WorkspaceId id, Workspace described) throws IOException {
        return described.dirty || (described.head != null && !onBranch(id, ObjectId.fromString(described.head)));
    }

    /** Whether a commit of the checkout is part of the space's branch in the shared repository. */
    private boolean onBranch(WorkspaceId id, ObjectId head) throws IOException {
        Repository repository = shared.repository();
        ObjectId branch = shared.ref(Constants.R_HEADS + id.branch());
        return branch != null && repository.getObjectDatabase().has(head)
                && SharedRepository.isAncestor(repository, head, branch);
    }

    /** The checkout's files under dmn/ and yaml/, as they are on disk now (saved or not). */
    Map<String, byte[]> workingFiles(WorkspaceId id) throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        for (String dir : new String[]{"dmn", "yaml"}) {
            Path d = store.checkoutOf(id).resolve(dir);
            if (!Files.isDirectory(d)) {
                continue;
            }
            try (var stream = Files.list(d)) {
                for (Path f : stream.toList()) {
                    String name = f.getFileName().toString();
                    if (Files.isRegularFile(f) && !name.startsWith(".")) {
                        files.put(dir + "/" + name, Files.readAllBytes(f));
                    }
                }
            }
        }
        return files;
    }

    /** Last time anything in a space was touched: its newest saved version or an unsaved edit. */
    Instant lastActivity(WorkspaceId id, String headWhen) throws IOException {
        Instant latest = headWhen == null ? Instant.EPOCH : Instant.parse(headWhen);
        Path checkout = store.checkoutOf(id);
        for (String dir : new String[]{"dmn", "yaml"}) {
            Path d = checkout.resolve(dir);
            if (!Files.isDirectory(d)) {
                continue;
            }
            try (java.util.stream.Stream<Path> files = Files.list(d)) {
                for (Path f : (Iterable<Path>) files::iterator) {
                    Instant modified = Files.getLastModifiedTime(f).toInstant();
                    if (modified.isAfter(latest)) {
                        latest = modified;
                    }
                }
            }
        }
        return latest;
    }

    /** The saved version (the branch) and whether this checkout matches it, has unsaved changes, or is behind. */
    Map<String, Object> savedState(WorkspaceId id) throws IOException, GitAPIException {
        Map<String, Object> state = new LinkedHashMap<>();
        ObjectId savedId = shared.ref(Constants.R_HEADS + id.branch());
        String saved = savedId == null ? null : savedId.getName();
        String here = null;
        boolean dirty = false;
        if (exists(id)) {
            try (Git git = Git.open(store.checkoutOf(id).toFile())) {
                ObjectId head = git.getRepository().resolve(Constants.HEAD);
                here = head == null ? null : head.getName();
                dirty = !ruleChanges(git.status().call()).isEmpty();
            }
        }
        boolean behind = saved != null && here != null && !saved.equals(here);
        state.put("state", behind ? (dirty ? "BEHIND_UNSAVED" : "BEHIND") : (dirty ? "UNSAVED" : "SAVED"));
        String[] meta = baselineOf(id);
        state.put("landed", store.landing(id, meta[1]));
        state.put("saved", saved);
        state.put("here", here);
        if (savedId != null) {
            try (RevWalk walk = new RevWalk(shared.repository())) {
                RevCommit c = walk.parseCommit(savedId);
                state.put("savedBy", c.getAuthorIdent().getName());
                state.put("savedOn", GitRuleStore.savedOn(c));
                state.put("savedAt", HistoryReader.time(c));
                state.put("savedMessage", c.getShortMessage());
            }
        }
        return state;
    }

    // --- the baseline record ----------------------------------------------------------------------

    /** Local metadata, deliberately inside .git so it never shows up as an uncommitted change. */
    static Path baselineMarker(Path checkout) {
        return checkout.resolve(Constants.DOT_GIT).resolve("camunda-eval-baseline");
    }

    boolean hasBaselineMarker(WorkspaceId id) {
        return Files.exists(baselineMarker(store.checkoutOf(id)));
    }

    /** The baseline and target line a space was created with, as recorded at creation. */
    String[] baselineOf(WorkspaceId id) throws IOException {
        Path marker = baselineMarker(store.checkoutOf(id));
        if (!Files.exists(marker)) {
            String[] meta = shared.readSpaceMeta(id);
            return meta != null ? meta : new String[]{"", properties.getMainBranch()};
        }
        List<String> lines = Files.readAllLines(marker);
        return new String[]{lines.isEmpty() ? "" : lines.get(0),
                lines.size() > 1 ? lines.get(1) : properties.getMainBranch()};
    }

    /**
     * Records a space's baseline and target line in the shared repository itself (refs/space-meta),
     * so every instance knows them. Returns the record's value.
     */
    ObjectId writeSpaceMeta(WorkspaceId id, String baseline, String targetLine) throws IOException {
        ObjectId blob;
        try (ObjectInserter inserter = shared.repository().newObjectInserter()) {
            blob = inserter.insert(Constants.OBJ_BLOB, (baseline + "\n" + targetLine + "\n").getBytes(StandardCharsets.UTF_8));
            inserter.flush();
        }
        String ref = GitRuleStore.SPACE_META + id.branch();
        ObjectId current = shared.ref(ref);
        if (!shared.cas(ref, current, blob)) {
            throw new IOException("could not record the baseline of " + id.branch() + ": it changed meanwhile");
        }
        return blob;
    }

    // --- creating, opening, restoring -------------------------------------------------------------

    /**
     * Creates the branch and its own checkout. The baseline decides the kind and the line this will
     * land on, so it is recorded at creation — in the checkout and under refs/space-meta, for every
     * instance — rather than inferred later. The new refs are sent after the locks are released.
     */
    Workspace create(WorkspaceId id, String startPoint, String baseline, String targetLine)
            throws IOException, GitAPIException {
        Workspace created;
        List<String> made;
        shared.refLock.lock();
        // Held until the checkout is complete: no save can reach a half-cloned space.
        Lock space = lock(id).writeLock();
        space.lock();
        try {
            if (exists(id)) {
                throw new IllegalStateException("working space already exists: " + id.branch());
            }
            Git.wrap(shared.repository()).branchCreate()
                    .setName(id.branch())
                    .setStartPoint(startPoint)
                    .setUpstreamMode(CreateBranchCommand.SetupUpstreamMode.NOTRACK)
                    .call();
            made = checkOut(id, baseline, targetLine);
            created = describe(id);
        } finally {
            space.unlock();
            shared.refLock.unlock();
        }
        gateway.sendMade(made);
        return created;
    }

    /**
     * Gives a space an own checkout on this instance, from its branch — to continue there what was
     * started elsewhere. The branch stays the one place it is written.
     */
    Workspace open(WorkspaceId id) throws IOException, GitAPIException {
        shared.refLock.lock();
        Lock space = lock(id).writeLock();
        space.lock();
        try {
            if (exists(id)) {
                return describe(id);
            }
            if (shared.ref(Constants.R_HEADS + id.branch()) == null) {
                throw new GitRuleStore.NoSuchSpace(id.branch());
            }
            String[] meta = shared.readSpaceMeta(id);
            Path checkout = store.checkoutOf(id);
            try {
                clone(id, checkout);
                Files.writeString(baselineMarker(checkout),
                        (meta == null ? "" : meta[0]) + "\n" + (meta == null ? properties.getMainBranch() : meta[1]) + "\n");
            } catch (IOException | GitAPIException | RuntimeException e) {
                if (Files.exists(checkout)) {
                    GitRuleStore.deleteRecursively(checkout); // no half checkout that would pass for a space
                }
                throw e;
            }
            return describe(id);
        } finally {
            space.unlock();
            shared.refLock.unlock();
        }
    }

    /** Recreates a space from an archived commit: its branch, its own checkout and its baseline record. */
    Workspace restore(WorkspaceId id, String sha, String baseline, String targetLine)
            throws IOException, GitAPIException {
        Workspace restored;
        List<String> made;
        shared.refLock.lock();
        Lock space = lock(id).writeLock();
        space.lock();
        try {
            if (shared.ref(Constants.R_HEADS + id.branch()) != null || exists(id)) {
                throw new IllegalStateException("a space called " + id.branch() + " exists again; restore it under another name");
            }
            Git.wrap(shared.repository()).branchCreate().setName(id.branch()).setStartPoint(sha)
                    .setUpstreamMode(CreateBranchCommand.SetupUpstreamMode.NOTRACK).call();
            made = checkOut(id, baseline, targetLine);
            restored = describe(id);
        } finally {
            space.unlock();
            shared.refLock.unlock();
        }
        gateway.sendMade(made);
        return restored;
    }

    /**
     * The checkout and the records of a branch just created; undone if any part fails, so no half
     * space is left behind. Returns the refs made, for the caller to send once its locks are released.
     */
    private List<String> checkOut(WorkspaceId id, String baseline, String targetLine) throws IOException, GitAPIException {
        String branch = Constants.R_HEADS + id.branch();
        String meta = GitRuleStore.SPACE_META + id.branch();
        Path checkout = store.checkoutOf(id);
        try {
            clone(id, checkout);
            // Inside .git, not the working tree: a marker file in the tree would make every fresh
            // working space dirty, and publishing is refused while a workspace is dirty.
            Files.writeString(baselineMarker(checkout), baseline + "\n" + targetLine + "\n");
            writeSpaceMeta(id, baseline, targetLine);
        } catch (IOException | GitAPIException | RuntimeException e) {
            if (Files.exists(checkout)) {
                GitRuleStore.deleteRecursively(checkout);
            }
            shared.cas(branch, shared.ref(branch), null);
            throw e;
        }
        List<String> made = Arrays.asList(branch, meta);
        // Made again here: a removal of the old one still pending takes only the old value off the remote.
        gateway.created(made);
        return made;
    }

    private void clone(WorkspaceId id, Path checkout) throws IOException, GitAPIException {
        Files.createDirectories(checkout);
        Git.cloneRepository()
                .setURI(shared.dir().toUri().toString())
                .setDirectory(checkout.toFile())
                .setBranch(id.branch())
                .call()
                .close();
    }

    // --- removing -----------------------------------------------------------------------------------

    /** Deletes a space here and, after the locks are released, on the remote — only while it still has what was deleted. */
    void delete(WorkspaceId id) throws IOException, GitAPIException {
        Map<String, ObjectId> removed;
        shared.refLock.lock();
        Lock space = lock(id).writeLock();
        space.lock();
        try {
            removed = removeHere(id, null);
            gateway.recordRemovals(removed, null);
        } finally {
            space.unlock();
            shared.refLock.unlock();
        }
        // Gone here; it must go from the remote too, or the next exchange would bring it back.
        gateway.sendRemovals(removed.keySet(), null);
    }

    /**
     * Removes a space on this instance only: its branch — compared against {@code expectedHead} when
     * given — its record and its checkout. The caller holds refLock and the space's write lock, and
     * decides what the remote is told. Returns the refs removed, with the values they had.
     */
    Map<String, ObjectId> removeHere(WorkspaceId id, ObjectId expectedHead) throws IOException {
        String branch = Constants.R_HEADS + id.branch();
        String meta = GitRuleStore.SPACE_META + id.branch();
        Map<String, ObjectId> removed = new LinkedHashMap<>();
        ObjectId head = shared.ref(branch);
        if (expectedHead != null && head != null && !head.equals(expectedHead)) {
            throw new IllegalStateException(id.branch() + " has a newer commit than the one shown; nothing was removed");
        }
        // The branch first, by compare-and-swap: if it moved, the checkout is left as it is.
        if (head != null) {
            if (!shared.cas(branch, head, null)) {
                throw new IllegalStateException(id.branch() + " changed meanwhile; nothing was removed");
            }
            removed.put(branch, head);
        }
        ObjectId record = shared.ref(meta);
        if (record != null && shared.cas(meta, record, null)) {
            removed.put(meta, record);
        }
        Path checkout = store.checkoutOf(id);
        if (Files.exists(checkout)) {
            GitRuleStore.deleteRecursively(checkout);
        }
        return removed;
    }

    // --- committing -------------------------------------------------------------------------------

    /**
     * Saves a version: commits the rule files in the space and moves its branch to the commit, here and
     * on the remote together, exclusively — no save, other commit, deletion or tidy-up of this space can
     * interleave. A version committed in the checkout but not on the branch (an earlier save the remote
     * refused) is saved by the next call, even with nothing new to commit.
     *
     * <p>Moving the branch is not an optimisation: publishing names this commit in a Kafka envelope, and
     * a sha nobody else can resolve is not provenance.
     */
    String commit(WorkspaceId id, String message, String author) throws IOException, GitAPIException {
        Lock lock = lock(id).writeLock();
        lock.lock();
        try {
            requireSpace(id);
            try (Git git = Git.open(store.checkoutOf(id).toFile())) {
                // Only the rule files, the same ones that make the space unsaved: a stray file elsewhere,
                // or a write still in progress, is neither committed nor counted.
                Map<String, String> changed = ruleChanges(git.status().call());
                stage(git, changed);
                ObjectId before = git.getRepository().resolve(Constants.HEAD);
                ObjectId savedId = shared.ref(Constants.R_HEADS + id.branch());
                String saved = savedId == null ? null : savedId.getName();
                if (before != null && saved != null && !before.getName().equals(saved)) {
                    Repository repository = shared.repository();
                    if (repository.getObjectDatabase().has(before) && SharedRepository.isAncestor(repository, before, savedId)) {
                        throw behind(id);
                    }
                }
                String sha;
                boolean made = false;
                if (changed.isEmpty()) {
                    if (before == null || before.getName().equals(saved)) {
                        throw new IllegalStateException("nothing to commit");
                    }
                    sha = before.getName(); // committed before but never saved to the branch: save it now
                } else {
                    sha = commitAll(git, message, author).getName();
                    made = true;
                }
                String holding = "refs/incoming/" + id.branch();
                try {
                    // The commit's objects go to the shared repository under a holding ref; the branch
                    // itself moves only below, by compare-and-swap, here and on the remote together.
                    git.push().setRemote("origin").setRefSpecs(new RefSpec("+" + sha + ":" + holding)).call();
                    RefTransaction.apply(store, Collections.singletonList(new RefTransaction.Move(
                            Constants.R_HEADS + id.branch(), savedId, ObjectId.fromString(sha))), false);
                } catch (RefTransaction.Refused e) {
                    if (made && before != null) {
                        git.reset().setMode(ResetCommand.ResetType.SOFT).setRef(before.getName()).call();
                    }
                    if ("REMOTE_UNREACHABLE".equals(e.code)) {
                        throw new GitRuleStore.NotSaved("REMOTE_UNREACHABLE", "the shared repository could not be reached, so nothing was committed; your changes are kept here, uncommitted — commit again when it can be reached");
                    }
                    if ("MOVED".equals(e.code) || "REMOTE_REFUSED".equals(e.code)) {
                        throw behind(id);
                    }
                    throw new GitRuleStore.NotSaved(e.code, e.getMessage());
                } catch (GitAPIException e) {
                    if (made && before != null) {
                        git.reset().setMode(ResetCommand.ResetType.SOFT).setRef(before.getName()).call();
                    }
                    throw new GitRuleStore.NotSaved("REMOTE_UNREACHABLE", "nothing was committed: " + e.getMessage());
                } finally {
                    ObjectId held = shared.ref(holding);
                    if (held != null) {
                        shared.cas(holding, held, null);
                    }
                }
                return sha;
            }
        } finally {
            lock.unlock();
        }
    }

    /** Stages exactly the rule files that changed: added or changed ones as they are, removed ones as gone. */
    private static void stage(Git git, Map<String, String> changed) throws GitAPIException {
        List<String> present = new ArrayList<>();
        List<String> gone = new ArrayList<>();
        for (Map.Entry<String, String> e : changed.entrySet()) {
            (Files.exists(git.getRepository().getWorkTree().toPath().resolve(e.getKey())) ? present : gone).add(e.getKey());
        }
        if (!present.isEmpty()) {
            org.eclipse.jgit.api.AddCommand add = git.add();
            present.forEach(add::addFilepattern);
            add.call();
        }
        if (!gone.isEmpty()) {
            org.eclipse.jgit.api.RmCommand rm = git.rm().setCached(true);
            gone.forEach(rm::addFilepattern);
            rm.call();
        }
    }

    RevCommit commitAll(Git git, String message, String author) throws GitAPIException {
        PersonIdent ident = new PersonIdent(
                author == null || author.isBlank() ? properties.getAuthorName() : author,
                properties.getAuthorEmail());
        return git.commit().setMessage(message).setAuthor(ident).setCommitter(store.committer(ident))
                .setAllowEmpty(false).call();
    }

    GitRuleStore.NotSaved behind(WorkspaceId id) throws IOException {
        String where = "";
        ObjectId saved = shared.ref(Constants.R_HEADS + id.branch());
        if (saved != null) {
            try (RevWalk walk = new RevWalk(shared.repository())) {
                RevCommit c = walk.parseCommit(saved);
                String on = GitRuleStore.savedOn(c);
                where = " (" + c.getAuthorIdent().getName() + (on == null ? "" : " on " + on) + ", “" + c.getShortMessage() + "”)";
            } catch (Exception ignored) {
                // the message is enough without it
            }
        }
        return new GitRuleStore.NotSaved("BEHIND", "this space has a newer commit" + where
                + "; nothing was committed — pull to continue from it. Your changes are kept, uncommitted");
    }

    // --- pulling and refreshing -------------------------------------------------------------------

    /**
     * Moves a space to a version made for it (a pull: what was brought in, merged with it), then its
     * checkout with it — only when the checkout holds nothing unsaved and is where the merge was
     * computed from, so nothing is lost and nothing stale is moved onto. The branch moves here and on
     * the remote together, by compare-and-swap, or not at all; the checkout follows only after that.
     *
     * @throws IllegalStateException the space or its checkout moved meanwhile
     * @throws GitRuleStore.NotSaved the remote could not be reached (REMOTE_UNREACHABLE)
     */
    void advance(WorkspaceId id, String expectedHead, String to) throws IOException, GitAPIException {
        Lock lock = lock(id).writeLock();
        lock.lock();
        try {
            requireSpace(id);
            try (Git git = Git.open(store.checkoutOf(id).toFile())) {
                if (!ruleChanges(git.status().call()).isEmpty()) {
                    throw new IllegalStateException("there are uncommitted changes in this space; commit or undo them first, then merge");
                }
                ObjectId head = git.getRepository().resolve(Constants.HEAD);
                ObjectId saved = shared.ref(Constants.R_HEADS + id.branch());
                if (head == null || !head.getName().equals(expectedHead) || saved == null || !expectedHead.equals(saved.getName())) {
                    throw new IllegalStateException("this space has a newer commit meanwhile; look at the changes again");
                }
                try {
                    RefTransaction.apply(store, Collections.singletonList(new RefTransaction.Move(
                            Constants.R_HEADS + id.branch(), saved, ObjectId.fromString(to))), false);
                } catch (RefTransaction.Refused e) {
                    if ("REMOTE_UNREACHABLE".equals(e.code)) {
                        throw new GitRuleStore.NotSaved("REMOTE_UNREACHABLE", "the shared repository could not be reached, so nothing was merged"
                                + " into this space; try again when it can be reached");
                    }
                    throw new IllegalStateException("MOVED".equals(e.code) || "REMOTE_REFUSED".equals(e.code)
                            ? "this space has a newer commit meanwhile; look at the changes again" : e.getMessage());
                }
                git.fetch().setRemote("origin").call();
                git.reset().setMode(ResetCommand.ResetType.HARD).setRef(to).call();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Refreshes a checkout that has unsaved changes onto the newer saved version: the checkout moves
     * to it and the merged files are written over it, still unsaved. Refused if anything changed since
     * the merge was computed.
     */
    void refreshWith(WorkspaceId id, String expectedHead, Map<String, byte[]> expectedFiles, String to,
                     Map<String, byte[]> result) throws IOException, GitAPIException {
        Lock lock = lock(id).writeLock();
        lock.lock();
        try {
            requireSpace(id);
            try (Git git = Git.open(store.checkoutOf(id).toFile())) {
                ObjectId head = git.getRepository().resolve(Constants.HEAD);
                if (head == null || !head.getName().equals(expectedHead) || !sameFiles(workingFiles(id), expectedFiles)) {
                    throw new IllegalStateException("files in this space changed while you were deciding; look again");
                }
                git.fetch().setRemote("origin").call();
                git.reset().setMode(ResetCommand.ResetType.HARD).setRef(to).call();
                Map<String, byte[]> now = workingFiles(id);
                for (String path : now.keySet()) {
                    if (!result.containsKey(path)) {
                        Files.deleteIfExists(store.checkoutOf(id).resolve(path));
                    }
                }
                for (Map.Entry<String, byte[]> e : result.entrySet()) {
                    limitium.art.camunda.backend.service.VersionedFiles.writeAtomically(store.checkoutOf(id).resolve(e.getKey()), e.getValue());
                }
            }
        } finally {
            lock.unlock();
        }
    }

    private static boolean sameFiles(Map<String, byte[]> a, Map<String, byte[]> b) {
        if (!a.keySet().equals(b.keySet())) {
            return false;
        }
        for (Map.Entry<String, byte[]> e : a.entrySet()) {
            if (!Arrays.equals(e.getValue(), b.get(e.getKey()))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Brings a space's checkout up to its branch after another instance moved it: only when the
     * checkout holds nothing of its own (no unsaved edits, no unshared version), so nothing is lost.
     * Returns false when it had to be left behind.
     */
    boolean refreshCheckout(WorkspaceId id) throws IOException, GitAPIException {
        Lock lock = lock(id).writeLock();
        lock.lock();
        try {
            requireSpace(id);
            try (Git git = Git.open(store.checkoutOf(id).toFile())) {
                git.fetch().setRemote("origin").call();
                Repository repository = git.getRepository();
                ObjectId head = repository.resolve(Constants.HEAD);
                ObjectId tip = repository.resolve(Constants.R_REMOTES + "origin/" + id.branch());
                if (tip == null || tip.equals(head)) {
                    return true;
                }
                if (!ruleChanges(git.status().call()).isEmpty()
                        || (head != null && !SharedRepository.isAncestor(repository, head, tip))) {
                    return false;
                }
                git.reset().setMode(ResetCommand.ResetType.HARD).setRef(tip.getName()).call();
                return true;
            }
        } finally {
            lock.unlock();
        }
    }
}
