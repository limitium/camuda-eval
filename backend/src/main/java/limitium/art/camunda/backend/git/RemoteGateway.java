package limitium.art.camunda.backend.git;

import limitium.art.camunda.backend.config.GitProperties;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.errors.NotSupportedException;
import org.eclipse.jgit.errors.TransportException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.NullProgressMonitor;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.transport.FetchResult;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.TagOpt;
import org.eclipse.jgit.transport.TrackingRefUpdate;
import org.eclipse.jgit.transport.Transport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The one way to the remote. Every fetch, update and removal goes through here, and every push is a
 * compare-and-swap there:
 *
 * <ul>
 *   <li>an update names the value it expects to replace — what this instance last saw there (its
 *       remote-tracking ref), or "absent" for a ref it creates — and a branch is never forced;</li>
 *   <li>a removal names the value removed here, kept with the pending removal, so it never removes
 *       newer work another instance sent meanwhile; refused, it is dropped and reported, never
 *       forced through;</li>
 *   <li>several refs that must move together go in one atomic push, or not at all;</li>
 *   <li>what the remote answered is read in one place ({@link #push}).</li>
 * </ul>
 *
 * The one exception is this instance's own server declaration under refs/instances, which only it
 * ever writes: that is sent as it is.
 *
 * <p>It also remembers what the last complete exchange agreed the remote held (the sync base), so a
 * round that fails part-way never mistakes a branch removed elsewhere for one that is new here.
 */
final class RemoteGateway {

    private static final Logger log = LoggerFactory.getLogger(RemoteGateway.class);

    /** Where each mirrored namespace of the remote is kept here: fetched with pruning, moved by every push. */
    static final String THERE_HEADS = Constants.R_REMOTES + "origin/";
    static final String THERE_META = Constants.R_REMOTES + "origin-space-meta/";
    static final String THERE_ARCHIVE = Constants.R_REMOTES + "origin-archive/";
    private static final String[][] MIRRORED = {
            {Constants.R_HEADS, THERE_HEADS},
            {GitRuleStore.SPACE_META, THERE_META},
            {BranchCleanup.ARCHIVE_PREFIX, THERE_ARCHIVE},
    };

    private final SharedRepository shared;
    private final GitProperties properties;
    /** Per ref: why its newest version has not reached the remote yet; absent when it has. */
    private final ConcurrentHashMap<String, String> notSent = new ConcurrentHashMap<>();
    /** Guards the pending removals and the sync base on disk: read, change, write as one step. */
    private final Object files = new Object();

    RemoteGateway(SharedRepository shared, GitProperties properties) {
        this.shared = shared;
        this.properties = properties;
    }

    boolean enabled() {
        return properties.hasRemote();
    }

    // --- what one push asks for, and what came of it ------------------------------------------------

    /** One ref to change on the remote. */
    static final class Update {
        final String ref;
        /** Where it should point; null removes it. */
        final ObjectId to;
        /** The value it must have there now for this to apply; null for "absent". */
        final ObjectId expected;
        /** False only for this instance's own record, which nothing else writes. */
        final boolean leased;

        private Update(String ref, ObjectId to, ObjectId expected, boolean leased) {
            this.ref = ref;
            this.to = to;
            this.expected = expected;
            this.leased = leased;
        }

        static Update leased(String ref, ObjectId to, ObjectId expected) {
            return new Update(ref, to, expected, true);
        }

        static Update own(String ref, ObjectId to) {
            return new Update(ref, to, null, false);
        }
    }

    /** What the remote did with one push. */
    static final class Outcome {
        final Set<String> done = new LinkedHashSet<>();
        /** Ref → why it was refused, in words a person can act on. */
        final Map<String, String> refused = new LinkedHashMap<>();
        /** The refused refs another instance moved (or created) first: the compare-and-swap said no. */
        final Set<String> changedThere = new HashSet<>();
        /** Set when nothing was sent: why the remote could not be reached. */
        String unreachable;
        /** Set when several refs had to move together and the remote cannot do that. */
        boolean notAtomic;

        boolean allDone() {
            return unreachable == null && !notAtomic && refused.isEmpty();
        }
    }

    /**
     * Pushes, never forcing a branch. {@code atomic}: all of them or none — refused whole when the
     * remote cannot promise that, rather than sent one by one.
     */
    Outcome push(List<Update> updates, boolean atomic) throws IOException {
        Outcome outcome = new Outcome();
        if (updates.isEmpty() || !enabled()) {
            return outcome; // without a remote, there is no one to tell
        }
        ReentrantLock remote = shared.remoteLock;
        remote.lock();
        try {
            Repository repository = shared.repository();
            shared.ensureOrigin();
            List<RemoteRefUpdate> asked = new ArrayList<>();
            for (Update u : updates) {
                // A branch is never forced. A record (a blob, an archive tag) cannot fast-forward, so one
                // that replaces another is forced — but only together with the value it replaces.
                boolean force = u.leased ? u.expected != null && !u.ref.startsWith(Constants.R_HEADS) : true;
                ObjectId expected = u.leased ? (u.expected == null ? ObjectId.zeroId() : u.expected) : null;
                asked.add(new RemoteRefUpdate(repository, null, u.to == null ? ObjectId.zeroId() : u.to, u.ref,
                        force, tracking(u.ref), expected));
            }
            PushResult result;
            try (Transport transport = Transport.open(repository, "origin")) {
                transport.setCredentialsProvider(shared.credentials());
                transport.setTimeout(properties.getRemoteTimeoutSeconds());
                transport.setPushAtomic(atomic);
                result = transport.push(NullProgressMonitor.INSTANCE, asked);
            } catch (TransportException e) {
                if (atomic && e.getMessage() != null && e.getMessage().toLowerCase().contains("atomic")) {
                    // Raised before a single command is sent: nothing moved there.
                    outcome.notAtomic = true;
                } else {
                    outcome.unreachable = RemoteUrls.withoutCredentials(e.getMessage());
                }
                return outcome;
            } catch (NotSupportedException | java.net.URISyntaxException e) {
                outcome.unreachable = RemoteUrls.withoutCredentials(e.getMessage());
                return outcome;
            }
            Map<String, ObjectId> seen = new LinkedHashMap<>();
            for (RemoteRefUpdate update : result.getRemoteUpdates()) {
                String ref = update.getRemoteName();
                switch (update.getStatus()) {
                    case OK:
                    case UP_TO_DATE:
                    case NON_EXISTING:
                        outcome.done.add(ref);
                        seen.put(ref, update.isDelete() ? null : update.getNewObjectId());
                        break;
                    case REJECTED_NONFASTFORWARD:
                    case REJECTED_REMOTE_CHANGED:
                        outcome.refused.put(ref, "another instance changed it on the remote first");
                        outcome.changedThere.add(ref);
                        break;
                    case REJECTED_NODELETE:
                        outcome.refused.put(ref, "the remote does not allow removing it");
                        break;
                    default:
                        outcome.refused.put(ref, update.getStatus()
                                + (update.getMessage() == null ? "" : ": " + update.getMessage()));
                }
            }
            recordSeen(seen);
            List<String> updated = new ArrayList<>();
            for (Map.Entry<String, ObjectId> e : seen.entrySet()) {
                notSent.remove(e.getKey());
                if (e.getValue() != null) {
                    updated.add(e.getKey());
                }
            }
            // A ref that just reached the remote with a value of its own is no longer one to remove.
            dropRemovals(updated);
            return outcome;
        } finally {
            remote.unlock();
        }
    }

    /** Moves refs there that moved here (one {@link RefTransaction}): each expected as this instance last saw it there. */
    Outcome move(List<RefTransaction.Move> moves) throws IOException {
        List<Update> updates = new ArrayList<>();
        for (RefTransaction.Move m : moves) {
            updates.add(Update.leased(m.ref, m.to, m.to == null ? m.from : lastSeenThere(m.ref)));
        }
        return push(updates, updates.size() > 1);
    }

    /**
     * Sends refs as they are here, each replacing exactly the value given (null: only if absent there),
     * one by one; best effort — what did not go is remembered as not sent, and the next exchange tries again.
     */
    Outcome send(Map<String, ObjectId> expectedThere) throws IOException {
        List<Update> updates = new ArrayList<>();
        for (Map.Entry<String, ObjectId> e : expectedThere.entrySet()) {
            ObjectId here = shared.ref(e.getKey());
            if (here != null) {
                updates.add(Update.leased(e.getKey(), here, e.getValue()));
            }
        }
        Outcome outcome = push(updates, false);
        for (Update u : updates) {
            if (outcome.unreachable != null) {
                notSent.put(u.ref, "the remote could not be reached: " + outcome.unreachable);
            } else if (outcome.refused.containsKey(u.ref)) {
                notSent.put(u.ref, outcome.changedThere.contains(u.ref)
                        ? "another instance changed it too; both are kept, and they need joining"
                        : outcome.refused.get(u.ref));
            }
        }
        return outcome;
    }

    /** Sends refs that are new here: each only if the remote does not have it yet. */
    Outcome sendNew(Collection<String> refs) throws IOException {
        Map<String, ObjectId> absent = new LinkedHashMap<>();
        for (String ref : refs) {
            absent.put(ref, null);
        }
        return send(absent);
    }

    // --- fetching ------------------------------------------------------------------------------------

    /**
     * Fetches what other instances sent. Branches, space records and archives mirror into their
     * remote-tracking namespaces, pruned, so a removal elsewhere can be seen; nothing here is
     * overwritten by a fetch. Versions come in as they are and never move; instance records as they are.
     * Returns the local refs a fetch refused to change, with why.
     */
    Map<String, String> fetch() throws IOException, GitAPIException {
        Map<String, String> refused = new TreeMap<>();
        ReentrantLock remote = shared.remoteLock;
        remote.lock();
        try {
            Repository repository = shared.repository();
            shared.ensureOrigin();
            Git git = Git.wrap(repository);
            List<RefSpec> mirrored = new ArrayList<>();
            for (String[] ns : MIRRORED) {
                mirrored.add(new RefSpec("+" + ns[0] + "*:" + ns[1] + "*"));
            }
            git.fetch().setRemote("origin").setCredentialsProvider(shared.credentials())
                    .setTimeout(properties.getRemoteTimeoutSeconds())
                    .setTagOpt(TagOpt.NO_TAGS)
                    .setRefSpecs(mirrored)
                    .setRemoveDeletedRefs(true)
                    .call();
            // Never pruned (an unsent one here would vanish) and versions never forced (a version means
            // one thing forever).
            FetchResult result = git.fetch().setRemote("origin").setCredentialsProvider(shared.credentials())
                    .setTimeout(properties.getRemoteTimeoutSeconds())
                    .setTagOpt(TagOpt.NO_TAGS)
                    .setRefSpecs(new RefSpec(Constants.R_TAGS + "*:" + Constants.R_TAGS + "*"),
                            new RefSpec("+" + Instances.PREFIX + "*:" + Instances.PREFIX + "*"))
                    .setRemoveDeletedRefs(false)
                    .call();
            for (TrackingRefUpdate update : result.getTrackingRefUpdates()) {
                if (update.getResult() == RefUpdate.Result.REJECTED || update.getResult() == RefUpdate.Result.LOCK_FAILURE) {
                    refused.put(update.getLocalName(), "differs between this instance and the remote; left as it is here");
                }
            }
            return refused;
        } finally {
            remote.unlock();
        }
    }

    /** The remote-tracking ref this instance keeps for a ref, or null for refs not mirrored (versions, records). */
    static String tracking(String ref) {
        for (String[] ns : MIRRORED) {
            if (ref.startsWith(ns[0])) {
                return ns[1] + ref.substring(ns[0].length());
            }
        }
        return null;
    }

    /** What this instance last saw of a ref on the remote; null when it saw none there (or does not mirror it). */
    ObjectId lastSeenThere(String ref) throws IOException {
        String tracking = tracking(ref);
        return tracking == null ? null : shared.ref(tracking);
    }

    /** Everything mirrored, as last seen there, by its name here (refs/heads/…, refs/space-meta/…, refs/archive/…). */
    Map<String, ObjectId> lastSeenThere() throws IOException {
        Map<String, ObjectId> there = new TreeMap<>();
        Repository repository = shared.repository();
        for (String[] ns : MIRRORED) {
            for (Ref ref : repository.getRefDatabase().getRefsByPrefix(ns[1])) {
                String name = ref.getName().substring(ns[1].length());
                if (!name.equals(Constants.HEAD) && ref.getObjectId() != null) {
                    there.put(ns[0] + name, ref.getObjectId());
                }
            }
        }
        return there;
    }

    // --- removals ------------------------------------------------------------------------------------

    /** A ref removed here that the remote still has to lose; kept on disk so a restart does not forget it. */
    static final class Removal {
        final String ref;
        /** The value removed here: the remote loses the ref only while it still has exactly this. Null for an entry an older version wrote. */
        final ObjectId expected;
        /** A ref that must be on the remote first (the archive keeping this branch's work); null for none. */
        final String requires;

        Removal(String ref, ObjectId expected, String requires) {
            this.ref = ref;
            this.expected = expected;
            this.requires = requires;
        }
    }

    private Path removalsFile() {
        return shared.dir().resolve(Constants.DOT_GIT).resolve("camunda-eval-pending-removals");
    }

    Map<String, Removal> pendingRemovals() throws IOException {
        synchronized (files) {
            Map<String, Removal> all = new LinkedHashMap<>();
            Path file = removalsFile();
            if (!Files.exists(file)) {
                return all;
            }
            for (String line : Files.readAllLines(file)) {
                String[] p = line.trim().split("\\s+");
                if (p.length == 0 || p[0].isEmpty()) {
                    continue;
                }
                ObjectId expected = p.length > 1 && ObjectId.isId(p[1]) ? ObjectId.fromString(p[1]) : null;
                all.put(p[0], new Removal(p[0], expected, p.length > 2 ? p[2] : null));
            }
            return all;
        }
    }

    private void writeRemovals(Map<String, Removal> all) throws IOException {
        StringBuilder text = new StringBuilder();
        for (Removal r : all.values()) {
            text.append(r.ref).append(' ').append(r.expected == null ? "-" : r.expected.name());
            if (r.requires != null) {
                text.append(' ').append(r.requires);
            }
            text.append('\n');
        }
        limitium.art.camunda.backend.service.VersionedFiles.writeAtomically(removalsFile(), text.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Records refs removed here, with the values they had, for removal from the remote; {@code requires}
     * names, per ref, a ref that must reach the remote first. Nothing to record without a remote.
     */
    void recordRemovals(Map<String, ObjectId> removed, Map<String, String> requires) throws IOException {
        if (!enabled() || removed.isEmpty()) {
            return;
        }
        synchronized (files) {
            Map<String, Removal> all = pendingRemovals();
            for (Map.Entry<String, ObjectId> e : removed.entrySet()) {
                all.put(e.getKey(), new Removal(e.getKey(), e.getValue(), requires == null ? null : requires.get(e.getKey())));
            }
            writeRemovals(all);
        }
    }

    /**
     * Refs were made (again) here while a removal of their old selves may still be pending. That
     * removal can only ever take the old value off the remote — it is leased to it — so it stays: the
     * old one must go before the new one can be sent, or the next exchange would take the old one's
     * work into the new ref as if it were newer. Only a removal of the very value made again is void.
     */
    void created(Collection<String> refs) throws IOException {
        if (refs.isEmpty()) {
            return;
        }
        List<String> same = new ArrayList<>();
        Map<String, Removal> pending = pendingRemovals();
        for (String ref : refs) {
            Removal r = pending.get(ref);
            if (r != null && r.expected != null && r.expected.equals(shared.ref(ref))) {
                same.add(ref);
            }
        }
        dropRemovals(same);
    }

    /** Sends refs just made here: first the removal of their old selves, where one is pending, then each only if absent there. */
    Outcome sendMade(Collection<String> refs) throws IOException {
        sendRemovals(refs, null);
        return sendNew(refs);
    }

    private void dropRemovals(Collection<String> refs) throws IOException {
        if (refs.isEmpty()) {
            return;
        }
        synchronized (files) {
            Map<String, Removal> all = pendingRemovals();
            if (all.keySet().removeAll(refs)) {
                writeRemovals(all);
            }
        }
    }

    /**
     * Removes pending refs from the remote — those named, or all with null — each only while it still
     * has the value removed here; one whose archive has not reached the remote yet waits for it. One
     * that another instance changed there meanwhile is kept there: the removal is dropped, logged and
     * returned with why ({@code kept}), and the next exchange brings it back here.
     */
    Outcome sendRemovals(Collection<String> only, Map<String, String> kept) throws IOException {
        if (!enabled()) {
            return new Outcome();
        }
        List<Update> updates = new ArrayList<>();
        for (Removal r : pendingRemovals().values()) {
            if (only != null && !only.contains(r.ref)) {
                continue;
            }
            if (r.requires != null && lastSeenThere(r.requires) == null) {
                continue; // its archive is not there yet: removing it now could lose the work elsewhere
            }
            // An entry from before removals carried their value: the remote loses it only if it still
            // has what this instance last saw there.
            ObjectId expected = r.expected != null ? r.expected : lastSeenThere(r.ref);
            updates.add(Update.leased(r.ref, null, expected));
        }
        Outcome outcome = push(updates, false);
        List<String> settled = new ArrayList<>(outcome.done);
        for (String ref : outcome.changedThere) {
            String why = "not removed from the remote: another instance changed it there after it was removed here, so it was kept"
                    + " and comes back at the next exchange";
            log.warn("{}: {}", ref, why);
            notSent.put(ref, why);
            if (kept != null) {
                kept.put(ref, why);
            }
            settled.add(ref);
        }
        dropRemovals(settled);
        if (outcome.unreachable != null && !updates.isEmpty()) {
            log.warn("could not remove {} from the remote yet: {}", updates.size() == 1 ? updates.get(0).ref : updates.size() + " refs",
                    outcome.unreachable);
        }
        return outcome;
    }

    // --- the sync base ------------------------------------------------------------------------------

    private Path baseFile() {
        return shared.dir().resolve(Constants.DOT_GIT).resolve("camunda-eval-sync-base");
    }

    /** What the remote held, as far as this instance and the remote last agreed; null before the first complete exchange. */
    Map<String, ObjectId> syncBase() throws IOException {
        synchronized (files) {
            Path file = baseFile();
            if (!Files.exists(file)) {
                return null;
            }
            Map<String, ObjectId> base = new TreeMap<>();
            for (String line : Files.readAllLines(file)) {
                String[] p = line.trim().split("\\s+");
                if (p.length == 2 && ObjectId.isId(p[1])) {
                    base.put(p[0], ObjectId.fromString(p[1]));
                }
            }
            return base;
        }
    }

    /** Written only when an exchange completed: a round that failed part-way leaves the last agreement as it was. */
    void saveSyncBase(Map<String, ObjectId> base) throws IOException {
        synchronized (files) {
            writeBase(base);
        }
    }

    private void writeBase(Map<String, ObjectId> base) throws IOException {
        StringBuilder text = new StringBuilder();
        for (Map.Entry<String, ObjectId> e : new TreeMap<>(base).entrySet()) {
            text.append(e.getKey()).append(' ').append(e.getValue().name()).append('\n');
        }
        limitium.art.camunda.backend.service.VersionedFiles.writeAtomically(baseFile(), text.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** A push the remote took is agreement too: what it now holds (null: no longer holds) joins the base. */
    private void recordSeen(Map<String, ObjectId> seen) throws IOException {
        Map<String, ObjectId> mirrored = new LinkedHashMap<>();
        for (Map.Entry<String, ObjectId> e : seen.entrySet()) {
            if (tracking(e.getKey()) != null) {
                mirrored.put(e.getKey(), e.getValue());
            }
        }
        if (mirrored.isEmpty()) {
            return;
        }
        synchronized (files) {
            Map<String, ObjectId> base = syncBase();
            if (base == null) {
                return; // the first exchange starts from what was last fetched
            }
            for (Map.Entry<String, ObjectId> e : mirrored.entrySet()) {
                if (e.getValue() == null) {
                    base.remove(e.getKey());
                } else {
                    base.put(e.getKey(), e.getValue());
                }
            }
            writeBase(base);
        }
    }

    // --- what has not reached the remote ----------------------------------------------------------

    void markNotSent(String ref, String reason) {
        notSent.put(ref, reason);
    }

    void clearNotSent(String ref) {
        notSent.remove(ref);
    }

    String notSentReason(String ref) {
        return notSent.get(ref);
    }

    Map<String, String> notSentAll() {
        return new TreeMap<>(notSent);
    }
}
