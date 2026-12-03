package limitium.art.camunda.backend.git;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * How instances meet: only through the remote repository. Each round fetches what other instances
 * sent, takes in what moved forward, sends what moved here, and reports what cannot be joined
 * without a person — never forcing anything either way (every push goes through {@link RemoteGateway}).
 *
 * <p>Per branch, comparing this instance (here) with the remote (there) and with what the two last
 * agreed on (the sync base, written only when a round completes):
 * <ul>
 *   <li>only there — new elsewhere: taken in;</li>
 *   <li>only here, and there before — removed elsewhere: removed here too, unless this instance
 *       holds work on it the remote never had, which is then sent back rather than lost; the main
 *       branch is never removed on the remote's word: it is kept, sent back and reported;</li>
 *   <li>only here, never there — new here: sent;</li>
 *   <li>there ahead — taken in (fast-forward), and a space's checkout follows when it holds nothing
 *       of its own;</li>
 *   <li>here ahead — sent;</li>
 *   <li>both moved — diverged: both versions kept, reported, nothing overwritten.</li>
 * </ul>
 * Space records (refs/space-meta) and archives (refs/archive) are reconciled the same way, so a
 * removal of either sticks. Versions (tags) are never moved: a tag that differs between the two is
 * reported, not replaced.
 */
public class RemoteSync {

    private static final Logger log = LoggerFactory.getLogger(RemoteSync.class);

    /** What one round did. */
    public static class Report {
        public String at;
        public boolean ok = true;
        public String error;
        public List<String> takenIn = new ArrayList<>();
        public List<String> sent = new ArrayList<>();
        public List<String> removed = new ArrayList<>();
        public Map<String, String> diverged = new TreeMap<>();
        public Map<String, String> refused = new TreeMap<>();
        /** Spaces whose checkout could not follow (unsaved edits here): saving will say so. */
        public List<String> leftBehind = new ArrayList<>();
    }

    private final GitRuleStore store;
    /** One round at a time; taken before any other lock and never while holding one. */
    private final ReentrantLock round = new ReentrantLock();
    private volatile Report last;
    /** Runs after every fetch, before sending: re-declares this instance's servers over whatever came in. */
    private volatile Runnable afterFetch = () -> { };

    public void afterFetch(Runnable hook) {
        this.afterFetch = hook == null ? () -> { } : hook;
    }

    public RemoteSync(GitRuleStore store) {
        this.store = store;
    }

    // A deploy-only instance (production) only reads the remote: it sends nothing but the declaration
    // of its own servers, which keeps its brokers from being claimed by another instance.
    private volatile boolean readOnly;

    public void readOnly(boolean readOnly) {
        this.readOnly = readOnly;
    }

    public boolean enabled() {
        return store.properties().isEnabled() && store.properties().hasRemote();
    }

    public Report last() {
        return last;
    }

    /** One round; never throws — a remote that cannot be reached is reported, the editor keeps working. */
    public Report run() {
        Report report = new Report();
        report.at = Instant.now().toString();
        if (!enabled()) {
            report.ok = false;
            report.error = "no remote repository is configured (dmn.git.remote-url)";
            return report;
        }
        round.lock();
        try {
            // An instance whose first clone failed has no repository yet: it never makes one up, it
            // tries the clone again, every round, until it works.
            if (!store.connect()) {
                report.ok = false;
                report.error = "not connected: the shared repository could not be cloned yet; the next exchange tries again";
            } else {
                exchange(report);
            }
        } catch (Exception e) {
            report.ok = false;
            report.error = RemoteUrls.withoutCredentials(e.getMessage());
            log.warn("sync with {} failed: {}", RemoteUrls.withoutCredentials(store.properties().getRemoteUrl()), report.error);
        } finally {
            round.unlock();
        }
        if (!report.diverged.isEmpty()) {
            log.warn("diverged from the remote: {}", report.diverged.keySet());
        }
        last = report;
        return report;
    }

    private void exchange(Report report) throws Exception {
        RemoteGateway gateway = store.gateway();
        // What the remote held when this instance last completed a round with it: a fetch prunes the
        // remote-tracking refs at once, so they alone cannot say what was there before a failed round.
        Map<String, ObjectId> base = gateway.syncBase();
        if (base == null) {
            base = gateway.lastSeenThere(); // the first round: what was last fetched
        }
        report.refused.putAll(gateway.fetch());
        afterFetch.run();
        Map<String, ObjectId> there = gateway.lastSeenThere();
        Map<String, ObjectId> toSend = new LinkedHashMap<>();
        List<WorkspaceId> toRefresh = new ArrayList<>();
        List<WorkspaceId> toRemove = new ArrayList<>();
        reconcileBranches(base, there, toSend, toRefresh, toRemove, report);
        for (WorkspaceId id : toRefresh) {
            try {
                if (!store.refreshCheckout(id)) {
                    report.leftBehind.add(id.branch());
                }
            } catch (Exception e) {
                report.leftBehind.add(id.branch());
            }
        }
        for (WorkspaceId id : toRemove) {
            removeHere(id, base.get(Constants.R_HEADS + id.branch()), report);
        }
        reconcileRecords(GitRuleStore.SPACE_META, base, there, toSend, report);
        reconcileRecords(BranchCleanup.ARCHIVE_PREFIX, base, there, toSend, report);
        send(toSend, report);
        gateway.saveSyncBase(gateway.lastSeenThere());
    }

    private void reconcileBranches(Map<String, ObjectId> base, Map<String, ObjectId> there,
                                   Map<String, ObjectId> toSend, List<WorkspaceId> toRefresh, List<WorkspaceId> toRemove,
                                   Report report) throws IOException {
        SharedRepository shared = store.shared();
        String mainBranch = store.properties().getMainBranch();
        ReentrantLock refLock = shared.refLock;
        refLock.lock();
        try {
            Repository repository = shared.repository();
            Map<String, ObjectId> here = refs(repository, Constants.R_HEADS);
            Set<String> pending = store.gateway().pendingRemovals().keySet();
            TreeSet<String> refs = new TreeSet<>(here.keySet());
            for (String ref : there.keySet()) {
                if (ref.startsWith(Constants.R_HEADS)) {
                    refs.add(ref);
                }
            }
            for (String ref : refs) {
                if (pending.contains(ref)) {
                    continue; // removed here, still to be removed there: sent below
                }
                String name = ref.substring(Constants.R_HEADS.length());
                ObjectId mine = here.get(ref);
                ObjectId theirs = there.get(ref);
                ObjectId seen = base.get(ref);
                WorkspaceId space = WorkspaceId.parse(name);
                if (theirs == null) {
                    if (name.equals(mainBranch)) {
                        // Never on the remote's word: without main there is nothing to land in.
                        report.refused.put(name, "the remote has no " + name + "; this instance keeps its own and sends it back");
                        toSend.put(ref, null);
                    } else if (seen != null && seen.equals(mine) && !holdsWork(space)) {
                        if (space != null) {
                            toRemove.add(space);
                        } else if (shared.cas(ref, mine, null)) {
                            report.removed.add(name);
                        }
                    } else {
                        toSend.put(ref, null); // new here, or work here the removal would lose
                    }
                } else if (mine == null) {
                    if (shared.cas(ref, null, theirs)) {
                        report.takenIn.add(name);
                    }
                } else if (!mine.equals(theirs)) {
                    if (SharedRepository.isAncestor(repository, mine, theirs)) {
                        if (shared.cas(ref, mine, theirs)) {
                            report.takenIn.add(name);
                            if (space != null && store.hasCheckout(space)) {
                                toRefresh.add(space);
                            }
                        }
                    } else if (SharedRepository.isAncestor(repository, theirs, mine)) {
                        toSend.put(ref, theirs);
                    } else if (space != null) {
                        // A space has one branch, on the remote: the single place it is written. A local
                        // version the remote never took (made before saves were all-or-nothing) is not
                        // lost: it stays in this checkout, which then reads as behind — refreshing merges
                        // it over the saved version as unsaved changes.
                        if (shared.cas(ref, mine, theirs)) {
                            report.takenIn.add(name);
                            store.clearNotSent(ref);
                        }
                    } else {
                        String why = "this instance and another both moved this branch; both are kept, and they need merging";
                        report.diverged.put(name, why);
                        store.markNotSent(ref, why);
                    }
                } else {
                    store.clearNotSent(ref);
                }
            }
        } finally {
            refLock.unlock();
        }
    }

    /**
     * Space records and archives, three ways like branches: a record removed elsewhere is removed here
     * (unless its space is kept here, when it goes back with it), one new here is sent, one changed on
     * one side only takes that side. Nothing is ever pushed back just because this instance still has it.
     */
    private void reconcileRecords(String prefix, Map<String, ObjectId> base, Map<String, ObjectId> there,
                                  Map<String, ObjectId> toSend, Report report) throws IOException {
        SharedRepository shared = store.shared();
        boolean records = prefix.equals(GitRuleStore.SPACE_META);
        ReentrantLock refLock = shared.refLock;
        refLock.lock();
        try {
            Repository repository = shared.repository();
            Map<String, ObjectId> here = refs(repository, prefix);
            Set<String> pending = store.gateway().pendingRemovals().keySet();
            TreeSet<String> refs = new TreeSet<>(here.keySet());
            for (String ref : there.keySet()) {
                if (ref.startsWith(prefix)) {
                    refs.add(ref);
                }
            }
            for (String ref : refs) {
                ObjectId mine = here.get(ref);
                ObjectId theirs = there.get(ref);
                if (pending.contains(ref) || java.util.Objects.equals(mine, theirs)) {
                    continue;
                }
                ObjectId seen = base.get(ref);
                // A space's record belongs with its branch: kept here while the branch is.
                boolean spaceKept = records && shared.ref(Constants.R_HEADS + ref.substring(prefix.length())) != null;
                if (theirs == null) {
                    if (seen != null && seen.equals(mine) && !spaceKept) {
                        shared.cas(ref, mine, null); // removed elsewhere
                    } else {
                        toSend.put(ref, null); // new here, or its space is kept here
                    }
                } else if (mine == null) {
                    shared.cas(ref, null, theirs);
                } else if (mine.equals(seen)) {
                    shared.cas(ref, mine, theirs); // changed there only
                } else if (theirs.equals(seen)) {
                    toSend.put(ref, theirs); // changed here only: replaces exactly what is there
                } else if (records) {
                    // Both differ and nothing says which is newer: the instance holding the space's
                    // checkout knows its baseline; without one, the remote's word stands.
                    WorkspaceId owner = WorkspaceId.parse(ref.substring(prefix.length()));
                    if (owner != null && store.hasCheckout(owner)) {
                        toSend.put(ref, theirs);
                    } else {
                        shared.cas(ref, mine, theirs);
                    }
                } else {
                    report.refused.put(ref, "differs between this instance and the remote; left as it is here");
                }
            }
        } finally {
            refLock.unlock();
        }
    }

    /** A space checkout here holding something the remote never had: unsaved edits, or a version not on its branch. */
    private boolean holdsWork(WorkspaceId space) {
        if (space == null || !store.hasCheckout(space)) {
            return false;
        }
        try {
            return store.holdsUnsharedWork(space);
        } catch (Exception e) {
            return true; // unsure: keep it
        }
    }

    private void removeHere(WorkspaceId id, ObjectId seen, Report report) {
        // Removed on another instance (a tidy-up there); removing it here must not count as a removal
        // still to send, and must not pass through the remote removal again.
        ReentrantLock refLock = store.lock();
        refLock.lock();
        Lock space = store.spaceLock(id).writeLock();
        space.lock();
        try {
            if (holdsWork(id)) {
                report.leftBehind.add(id.branch());
                return; // sent back at the next round: the removal would lose it
            }
            store.removeSpaceHere(id, seen);
            report.removed.add(id.branch());
        } catch (Exception e) {
            report.refused.put(id.branch(), "could not remove it here: " + e.getMessage());
        } finally {
            space.unlock();
            refLock.unlock();
        }
    }

    private void send(Map<String, ObjectId> toSend, Report report) throws IOException {
        RemoteGateway gateway = store.gateway();
        Map<String, ObjectId> updates = new LinkedHashMap<>();
        if (!readOnly) {
            updates.putAll(toSend);
            // Versions made here: each sent only where the remote has none of that name, so one that
            // differs there is refused and reported, never replaced either way.
            for (String tag : refs(store.repository(), Constants.R_TAGS).keySet()) {
                updates.putIfAbsent(tag, null);
            }
        }
        if (!updates.isEmpty()) {
            RemoteGateway.Outcome outcome = gateway.send(updates);
            if (outcome.unreachable != null) {
                throw new IOException(outcome.unreachable);
            }
            for (String ref : updates.keySet()) {
                boolean branch = ref.startsWith(Constants.R_HEADS);
                if (outcome.refused.containsKey(ref)) {
                    String why = outcome.changedThere.contains(ref)
                            ? (branch ? "another instance committed to it too; both are kept, and they need joining"
                            : "differs between this instance and the remote; left as it is here")
                            : outcome.refused.get(ref);
                    report.refused.put(ref, why);
                    if (branch) {
                        store.markNotSent(ref, why);
                    }
                } else if (branch && toSend.containsKey(ref)) {
                    report.sent.add(ref.substring(Constants.R_HEADS.length()));
                }
            }
        }
        // This instance's declaration of its servers: only it writes that ref, so it is sent as it is.
        String mine = Instances.PREFIX + store.instance();
        ObjectId declared = store.instance().isEmpty() ? null : store.shared().ref(mine);
        if (declared != null) {
            RemoteGateway.Outcome outcome = gateway.push(List.of(RemoteGateway.Update.own(mine, declared)), false);
            report.refused.putAll(outcome.refused);
        }
        // Removals last: an archive sent above is there before the branch it keeps is removed.
        if (!readOnly) {
            Map<String, String> kept = new TreeMap<>();
            RemoteGateway.Outcome removed = gateway.sendRemovals(null, kept);
            report.refused.putAll(kept);
            for (Map.Entry<String, String> e : removed.refused.entrySet()) {
                if (!removed.changedThere.contains(e.getKey())) {
                    report.refused.put(e.getKey(), e.getValue());
                }
            }
        }
    }

    private static Map<String, ObjectId> refs(Repository repository, String prefix) throws IOException {
        Map<String, ObjectId> refs = new LinkedHashMap<>();
        for (Ref ref : repository.getRefDatabase().getRefsByPrefix(prefix)) {
            if (!ref.getName().equals(prefix + Constants.HEAD) && ref.getObjectId() != null && !ref.isSymbolic()) {
                refs.put(ref.getName(), ref.getObjectId());
            }
        }
        return refs;
    }
}
