package limitium.art.camunda.backend.git;

import limitium.art.camunda.backend.config.GitProperties;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.revwalk.filter.RevFilter;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The shared repository: the one every work space is cloned from and every line, version and space
 * record lives in. It is opened once and kept open — a {@link Repository} is safe to share between
 * threads; walks, readers and inserters are made per use — and closed when the application stops.
 *
 * <p>It also holds the locks that order everything touching it, and the one compare-and-swap every
 * local ref move goes through.
 */
final class SharedRepository implements AutoCloseable {

    private final GitProperties properties;
    private final Path dir;
    private final Object opening = new Object();
    private volatile Repository repository;
    private volatile boolean closed;

    /** Server-wide: creating, deleting, restoring spaces; tidying; moving shared refs. */
    final ReentrantLock refLock = new ReentrantLock();
    /**
     * One lifecycle action at a time on this instance — a landing or a release — taken before
     * refLock. Instances do not share it: between them, the remote's compare-and-swap decides.
     */
    final ReentrantLock lifecycleLock = new ReentrantLock();
    /** Fetching from and pushing to the remote, one conversation at a time; a leaf lock. */
    final ReentrantLock remoteLock = new ReentrantLock();

    SharedRepository(GitProperties properties, Path dir) {
        this.properties = properties;
        this.dir = dir;
    }

    Path dir() {
        return dir;
    }

    /** Whether there is a repository yet: there is none while a configured remote could not be cloned. */
    boolean exists() {
        return Files.exists(dir.resolve(Constants.DOT_GIT));
    }

    Repository repository() throws IOException {
        Repository open = repository;
        if (open != null) {
            return open;
        }
        synchronized (opening) {
            if (repository == null) {
                if (closed) {
                    throw new IOException("the rule repository is closed");
                }
                if (!exists()) {
                    throw new IOException(properties.hasRemote()
                            ? "not connected: the shared repository " + RemoteUrls.withoutCredentials(properties.getRemoteUrl())
                            + " has not been cloned yet; every exchange tries again"
                            : "the rule repository at " + dir + " is not initialised");
                }
                repository = Git.open(dir.toFile()).getRepository();
            }
            return repository;
        }
    }

    @Override
    public void close() {
        synchronized (opening) {
            closed = true;
            if (repository != null) {
                repository.close();
                repository = null;
            }
        }
    }

    // --- refs ----------------------------------------------------------------------------------

    /** A ref's value, or null when there is no such ref. */
    ObjectId ref(String name) throws IOException {
        Ref ref = repository().exactRef(name);
        return ref == null ? null : ref.getObjectId();
    }

    /**
     * Compare-and-swap on one ref; {@code expected} or {@code to} null for "absent". The single place a
     * ref moves locally, so every move is checked against the value it was decided on.
     */
    boolean cas(String ref, ObjectId expected, ObjectId to) throws IOException {
        RefUpdate update = repository().updateRef(ref);
        update.setExpectedOldObjectId(expected == null ? ObjectId.zeroId() : expected);
        update.setForceUpdate(true);
        RefUpdate.Result result;
        if (to == null) {
            result = update.delete();
        } else {
            update.setNewObjectId(to);
            result = update.update();
        }
        switch (result) {
            case NEW:
            case FAST_FORWARD:
            case FORCED:
            case NO_CHANGE:
                return true;
            default:
                return false;
        }
    }

    // --- the remote --------------------------------------------------------------------------------

    CredentialsProvider credentials() {
        if (properties.getUsername() == null || properties.getUsername().isBlank()) {
            return null;
        }
        return new UsernamePasswordCredentialsProvider(properties.getUsername(), properties.getToken());
    }

    /** The shared repository talks to the remote as origin; one first made offline gains it here. */
    void ensureOrigin() throws IOException {
        Repository repo = repository();
        if (repo.getConfig().getString("remote", "origin", "url") == null) {
            try {
                Git.wrap(repo).remoteAdd().setName("origin").setUri(new URIish(properties.getRemoteUrl())).call();
            } catch (java.net.URISyntaxException e) {
                throw new IOException("dmn.git.remote-url is not a repository address: " + e.getMessage(), e);
            } catch (GitAPIException e) {
                throw new IOException("could not record the remote: " + e.getMessage(), e);
            }
        }
    }

    // --- space records -----------------------------------------------------------------------------

    /** A space's baseline, target line and home instance, as recorded under refs/space-meta; null when none. */
    String[] readSpaceMeta(WorkspaceId id) throws IOException {
        ObjectId blob = ref(GitRuleStore.SPACE_META + id.branch());
        if (blob == null) {
            return null;
        }
        String[] lines = new String(repository().open(blob).getBytes(), StandardCharsets.UTF_8).split("\n");
        return new String[]{lines.length > 0 ? lines[0] : "", lines.length > 1 ? lines[1] : properties.getMainBranch(),
                lines.length > 2 ? lines[2].trim() : ""};
    }

    // --- history helpers, shared by everything that reads it -----------------------------------

    static boolean isAncestor(Repository repository, ObjectId ancestor, ObjectId of) throws IOException {
        try (RevWalk walk = new RevWalk(repository)) {
            return walk.isMergedInto(walk.parseCommit(ancestor), walk.parseCommit(of));
        }
    }

    /** The newest commit two commits share; null when they share none. */
    static ObjectId mergeBase(Repository repository, ObjectId a, ObjectId b) throws IOException {
        try (RevWalk walk = new RevWalk(repository)) {
            walk.setRevFilter(RevFilter.MERGE_BASE);
            walk.markStart(walk.parseCommit(a));
            walk.markStart(walk.parseCommit(b));
            RevCommit base = walk.next();
            return base == null ? null : base.copy();
        }
    }

    /** A line's own history: its commits following first parents only, newest first, at most {@code limit}. */
    static List<RevCommit> firstParents(RevWalk walk, RevCommit tip, int limit) throws IOException {
        List<RevCommit> chain = new ArrayList<>();
        RevCommit current = tip;
        while (current != null && chain.size() < limit) {
            walk.parseHeaders(current);
            chain.add(current);
            current = current.getParentCount() > 0 ? current.getParent(0) : null;
        }
        return chain;
    }
}
