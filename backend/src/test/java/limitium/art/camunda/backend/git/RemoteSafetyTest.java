package limitium.art.camunda.backend.git;

import limitium.art.camunda.backend.config.GitProperties;
import limitium.art.camunda.backend.lifecycle.TestGate;
import limitium.art.camunda.backend.service.TestExecutionService;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Two instances and one remote, each test a way work used to be lost or a removal undone: removals
 * that took newer work with them, a round failing half-way, records pushed back after their removal,
 * a checkout holding a version its branch never got, a pull that moved only here, a removal that
 * outlived the ref made again, a first start with the remote away, and a landing chain on a remote
 * that cannot push atomically.
 */
class RemoteSafetyTest {

    private Path root;
    private Path remote;
    private final List<GitRuleStore> stores = new ArrayList<>();

    @BeforeEach
    void setUp() {
        root = Path.of("build/tmp/remote-safety-test", String.valueOf(System.nanoTime())).toAbsolutePath();
        remote = root.resolve("remote.git");
    }

    @AfterEach
    void tearDown() {
        stores.forEach(GitRuleStore::close);
    }

    private void bareRemote() throws Exception {
        Git.init().setBare(true).setDirectory(remote.toFile()).setInitialBranch("main").call().close();
    }

    private GitRuleStore instance(String name) throws Exception {
        GitProperties p = new GitProperties();
        p.setEnabled(true);
        p.setRemoteUrl(remote.toUri().toString());
        p.setIdleGraceDays(0);
        p.setStaleAfterDays(30);
        GitRuleStore store = new GitRuleStore(p, root.resolve(name));
        store.setInstance(name);
        store.initialise();
        stores.add(store);
        return store;
    }

    private static WorkspaceId space(String owner, String name) {
        return WorkspaceId.of(WorkspaceId.Kind.FEATURE, owner, name);
    }

    private ObjectId there(String ref) throws Exception {
        try (Repository r = Git.open(remote.toFile()).getRepository()) {
            return r.resolve(ref);
        }
    }

    private void away(Runnable whileAway) throws Exception {
        Path aside = root.resolve("remote-away.git");
        Files.move(remote, aside);
        try {
            whileAway.run();
        } finally {
            Files.move(aside, remote);
        }
    }

    private interface Step {
        void run() throws Exception;
    }

    private static Runnable quietly(Step step) {
        return () -> {
            try {
                step.run();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
    }

    /** Two instances on one remote, both through a first exchange. */
    private GitRuleStore[] two() throws Exception {
        bareRemote();
        GitRuleStore a = instance("a");
        assertTrue(new RemoteSync(a).run().ok);
        GitRuleStore b = instance("b");
        assertTrue(new RemoteSync(b).run().ok);
        return new GitRuleStore[]{a, b};
    }

    // --- 1: a removal never takes newer work with it ----------------------------------------------

    @Test
    @DisplayName("deleting a space removes it from the remote only while the remote still has what was deleted")
    void deletionIsLeased() throws Exception {
        GitRuleStore[] ab = two();
        GitRuleStore a = ab[0];
        GitRuleStore b = ab[1];
        RemoteSync syncA = new RemoteSync(a);
        RemoteSync syncB = new RemoteSync(b);
        WorkspaceId id = space("alice", "promo");
        a.createWorkspace(id, "main", "main");
        Files.writeString(a.checkoutOf(id).resolve("dmn/pricing.dmn"), "v1");
        a.commit(id, "v1", "alice");
        syncB.run();
        b.openWorkspace(id);
        Files.writeString(b.checkoutOf(id).resolve("dmn/pricing.dmn"), "v2 on b");
        String newer = b.commit(id, "v2", "alice");

        a.deleteWorkspace(id); // a never saw v2

        assertEquals(ObjectId.fromString(newer), there(Constants.R_HEADS + id.branch()), "b's newer commit is still on the remote");
        assertTrue(a.gateway().pendingRemovals().isEmpty(), "the refused removal is dropped, not retried");
        assertTrue(a.notSentAll().getOrDefault(id.branch(), "").contains("kept"), String.valueOf(a.notSentAll()));
        RemoteSync.Report atB = syncB.run();
        assertFalse(atB.removed.contains(id.branch()), String.valueOf(atB.removed));
        assertEquals(newer, b.sharedHead(id), "and b keeps its copy");
        assertTrue(Files.exists(b.checkoutOf(id).resolve("dmn/pricing.dmn")));
        syncA.run();
        assertEquals(newer, a.sharedHead(id), "the space comes back to a, at b's commit");
    }

    @Test
    @DisplayName("a removal waiting for the remote is dropped, not forced, if the space moved there meanwhile")
    void pendingRemovalIsLeased() throws Exception {
        GitRuleStore[] ab = two();
        GitRuleStore a = ab[0];
        GitRuleStore b = ab[1];
        WorkspaceId id = space("alice", "promo");
        a.createWorkspace(id, "main", "main");
        Files.writeString(a.checkoutOf(id).resolve("dmn/pricing.dmn"), "v1");
        a.commit(id, "v1", "alice");
        new RemoteSync(b).run();
        b.openWorkspace(id);

        away(quietly(() -> a.deleteWorkspace(id)));
        assertNotNull(a.gateway().pendingRemovals().get(Constants.R_HEADS + id.branch()), "waiting for the remote");
        Files.writeString(b.checkoutOf(id).resolve("dmn/pricing.dmn"), "v2 on b");
        String newer = b.commit(id, "v2", "alice");

        RemoteSync.Report report = new RemoteSync(a).run();
        assertTrue(report.ok, report.error);
        assertTrue(report.refused.containsKey(Constants.R_HEADS + id.branch()), String.valueOf(report.refused));
        assertEquals(ObjectId.fromString(newer), there(Constants.R_HEADS + id.branch()), "never removed: b's work is there");
        assertTrue(a.gateway().pendingRemovals().isEmpty());
    }

    @Test
    @DisplayName("closing a release branch removes it from the remote only while it is where it was closed")
    void lineRemovalIsLeased() throws Exception {
        GitRuleStore[] ab = two();
        GitRuleStore a = ab[0];
        GitRuleStore b = ab[1];
        a.shared().cas(Constants.R_HEADS + "release/1.0", null, a.shared().ref(Constants.R_HEADS + "main"));
        a.gateway().sendNew(List.of(Constants.R_HEADS + "release/1.0"));
        new RemoteSync(b).run();
        // b moves the line on the remote; a closes it as it last saw it.
        ObjectId moved = commitOn(b, "release/1.0", "fix on b");
        Map<String, ObjectId> removed = Map.of(Constants.R_HEADS + "release/1.0", a.shared().ref(Constants.R_HEADS + "release/1.0"));
        a.shared().cas(Constants.R_HEADS + "release/1.0", removed.values().iterator().next(), null);
        a.gateway().recordRemovals(removed, null);
        a.gateway().sendRemovals(removed.keySet(), null);
        assertEquals(moved, there(Constants.R_HEADS + "release/1.0"), "b's commit on the line survives");
    }

    /** A commit on a line made in memory and moved like any landing: here and on the remote. */
    private static ObjectId commitOn(GitRuleStore store, String line, String message) throws Exception {
        Repository repository = store.repository();
        ObjectId tip = store.shared().ref(Constants.R_HEADS + line);
        ObjectId commit;
        try (org.eclipse.jgit.lib.ObjectInserter inserter = repository.newObjectInserter();
             org.eclipse.jgit.revwalk.RevWalk walk = new org.eclipse.jgit.revwalk.RevWalk(repository)) {
            org.eclipse.jgit.lib.CommitBuilder c = new org.eclipse.jgit.lib.CommitBuilder();
            c.setTreeId(walk.parseCommit(tip).getTree());
            c.setParentId(tip);
            org.eclipse.jgit.lib.PersonIdent who = new org.eclipse.jgit.lib.PersonIdent("t", "t@t");
            c.setAuthor(who);
            c.setCommitter(who);
            c.setMessage(message);
            commit = inserter.insert(c);
            inserter.flush();
        }
        RefTransaction.apply(store, List.of(new RefTransaction.Move(Constants.R_HEADS + line, tip, commit)));
        return commit;
    }

    // --- 5: a round that fails half-way never mistakes a removal elsewhere for new work -------------

    @Test
    @DisplayName("a space removed elsewhere stays removed even when the round that first saw it failed after fetching")
    void failedRoundKeepsTheBase() throws Exception {
        GitRuleStore[] ab = two();
        GitRuleStore a = ab[0];
        GitRuleStore b = ab[1];
        RemoteSync syncB = new RemoteSync(b);
        WorkspaceId id = space("alice", "gone");
        a.createWorkspace(id, "main", "main");
        Files.writeString(a.checkoutOf(id).resolve("dmn/x.dmn"), "x");
        a.commit(id, "x", "alice");
        assertTrue(syncB.run().ok);
        assertNotNull(b.sharedHead(id));

        a.deleteWorkspace(id);
        syncB.afterFetch(() -> {
            throw new IllegalStateException("the round breaks after the fetch");
        });
        assertFalse(syncB.run().ok);
        syncB.afterFetch(null);
        RemoteSync.Report next = syncB.run();
        assertTrue(next.ok, next.error);
        assertTrue(next.removed.contains(id.branch()), "removed here as removed elsewhere: " + next.removed + " sent " + next.sent);
        assertNull(b.sharedHead(id));
        assertNull(there(Constants.R_HEADS + id.branch()), "and never sent back to the remote");
    }

    // --- 6: removals of space records and archives stick --------------------------------------------

    @Test
    @DisplayName("a deleted space's record is not pushed back, and a space made again with its name gets its own record")
    void spaceRecordsFollowTheirSpace() throws Exception {
        GitRuleStore[] ab = two();
        GitRuleStore a = ab[0];
        GitRuleStore b = ab[1];
        RemoteSync syncA = new RemoteSync(a);
        RemoteSync syncB = new RemoteSync(b);
        WorkspaceId id = space("alice", "promo");
        String meta = GitRuleStore.SPACE_META + id.branch();
        a.createWorkspace(id, "main", "main");
        syncB.run();
        assertNotNull(b.shared().ref(meta), "the record travelled");

        a.deleteWorkspace(id);
        assertNull(there(meta));
        syncB.run();
        assertNull(b.shared().ref(meta), "removed with its space on b");
        syncA.run();
        syncB.run();
        assertNull(there(meta), "and nobody sends it back");

        a.createWorkspace(id, "main", "release/9.9");
        syncB.run();
        assertEquals("release/9.9", b.readSpaceMeta(id)[1], "the new space's record, not the old one");
        syncA.run();
        assertEquals("release/9.9", a.readSpaceMeta(id)[1]);
        assertEquals("release/9.9", a.describe(id).targetLine);
    }

    @Test
    @DisplayName("a restored archive is gone for good, on every instance")
    void restoredArchiveStaysGone() throws Exception {
        GitRuleStore[] ab = two();
        GitRuleStore a = ab[0];
        GitRuleStore b = ab[1];
        RemoteSync syncA = new RemoteSync(a);
        RemoteSync syncB = new RemoteSync(b);
        BranchCleanup cleanupA = new BranchCleanup(a, a.properties());
        BranchCleanup cleanupB = new BranchCleanup(b, b.properties());
        WorkspaceId id = space("carol", "old");
        a.createWorkspace(id, "main", "main");
        Files.writeString(a.checkoutOf(id).resolve("dmn/x.dmn"), "x");
        String head = a.commit(id, "x", "carol");
        Instant later = Instant.now().plus(Duration.ofDays(60));
        BranchCleanup.Item item = cleanupA.plan(later).items.stream().filter(i -> i.id.equals(id.branch())).findFirst().orElseThrow();
        assertEquals(BranchCleanup.Action.ARCHIVE, item.action);
        cleanupA.apply(Collections.singletonMap(item.id, item.head), "bob", later);
        assertNull(there(Constants.R_HEADS + id.branch()), "removed from the remote once its archive was there");
        syncB.run();
        assertEquals(1, cleanupB.archived().size());

        Workspace restored = cleanupA.restore(cleanupA.archived().get(0).ref);
        assertEquals(head, restored.head);
        syncB.run();
        syncA.run();
        syncB.run();
        assertTrue(cleanupA.archived().isEmpty(), "not brought back to a");
        assertTrue(cleanupB.archived().isEmpty(), "removed on b too");
        assertEquals(head, b.sharedHead(id), "and the space itself is back everywhere");
    }

    // --- 7: a checkout holding a version its branch never got is work ------------------------------

    @Test
    @DisplayName("a space removed elsewhere is kept here while its checkout holds a commit its branch never got")
    void unsharedCommitIsWork() throws Exception {
        GitRuleStore[] ab = two();
        GitRuleStore a = ab[0];
        GitRuleStore b = ab[1];
        WorkspaceId id = space("alice", "promo");
        a.createWorkspace(id, "main", "main");
        Files.writeString(a.checkoutOf(id).resolve("dmn/x.dmn"), "x");
        a.commit(id, "x", "alice");
        new RemoteSync(b).run();
        b.openWorkspace(id);
        RevCommit local;
        try (Git git = Git.open(b.checkoutOf(id).toFile())) {
            Files.writeString(b.checkoutOf(id).resolve("dmn/x.dmn"), "only in b's checkout");
            git.add().addFilepattern("dmn/x.dmn").call();
            local = git.commit().setMessage("never shared").call();
        }
        assertFalse(b.isDirty(id), "nothing unsaved in the files");
        assertTrue(b.holdsUnsharedWork(id), "but a version the branch never got");

        a.deleteWorkspace(id);
        RemoteSync.Report report = new RemoteSync(b).run();
        assertFalse(report.removed.contains(id.branch()), String.valueOf(report.removed));
        try (Git git = Git.open(b.checkoutOf(id).toFile())) {
            assertEquals(local, git.getRepository().resolve(Constants.HEAD), "the checkout and its commit are kept");
        }
    }

    // --- 8: a pull moves the space everywhere or nowhere ----------------------------------------------

    @Test
    @DisplayName("a pull with the remote unreachable moves nothing, here included")
    void pullIsAllOrNothing() throws Exception {
        bareRemote();
        GitRuleStore a = instance("a");
        RemoteSync sync = new RemoteSync(a);
        assertTrue(sync.run().ok);
        Landing landing = new Landing(a, sync, new TestGate(a, new TestExecutionService()));
        WorkspaceId id = space("alice", "promo");
        a.createWorkspace(id, "main", "main");
        Files.writeString(a.checkoutOf(id).resolve("dmn/pricing.dmn"), LifecycleTest.dmn("7%"));
        Files.writeString(a.checkoutOf(id).resolve("yaml/pricing.yaml"), LifecycleTest.spec("7%"));
        String before = a.commit(id, "seven", "alice");
        commitOn(a, "main", "main moves on");
        Landing.Result check = landing.pull(id, "main", null, null, false, "alice");
        assertEquals("CLEAN", check.status, check.message);

        away(quietly(() -> {
            Landing.Refused refused = assertThrows(Landing.Refused.class,
                    () -> landing.pull(id, "main", null, before, true, "alice"));
            assertEquals("REMOTE_UNREACHABLE", refused.code);
        }));
        assertEquals(before, a.sharedHead(id), "the branch did not move here");
        assertEquals(ObjectId.fromString(before), there(Constants.R_HEADS + id.branch()), "nor there");
        try (Git git = Git.open(a.checkoutOf(id).toFile())) {
            assertEquals(before, git.getRepository().resolve(Constants.HEAD).getName(), "nor the checkout");
        }
        assertEquals("PULLED", landing.pull(id, "main", null, before, true, "alice").status, "and it works once the remote is back");
        assertEquals(a.sharedHead(id), there(Constants.R_HEADS + id.branch()).getName());
    }

    // --- 9: a ref made again is not removed by the removal of its old self ---------------------------

    @Test
    @DisplayName("a space made again while its old removal waits for the remote survives that removal")
    void recreatedSpaceSurvivesItsOldRemoval() throws Exception {
        bareRemote();
        GitRuleStore a = instance("a");
        RemoteSync sync = new RemoteSync(a);
        assertTrue(sync.run().ok);
        WorkspaceId id = space("alice", "again");
        a.createWorkspace(id, "main", "main");
        Files.writeString(a.checkoutOf(id).resolve("dmn/x.dmn"), "old");
        a.commit(id, "old", "alice");

        String old = a.sharedHead(id);
        away(quietly(() -> {
            a.deleteWorkspace(id);
            a.createWorkspace(id, "main", "release/2.0");
        }));
        String made = a.sharedHead(id);
        assertFalse(made.equals(old));
        RemoteSync.Report report = sync.run();
        assertTrue(report.ok, report.error);
        assertEquals(made, a.sharedHead(id), "the new space is kept here, not taken back to the old one");
        assertTrue(Files.exists(a.checkoutOf(id).resolve(Constants.DOT_GIT)));
        report = sync.run();
        assertTrue(report.ok, report.error);
        assertEquals(made, a.sharedHead(id));
        assertEquals(made, there(Constants.R_HEADS + id.branch()).getName(), "the old one left the remote, the new one arrived");
        assertEquals("release/2.0", a.readSpaceMeta(id)[1]);
        assertEquals(a.shared().ref(GitRuleStore.SPACE_META + id.branch()), there(GitRuleStore.SPACE_META + id.branch()),
                "with its own record");
        assertTrue(a.gateway().pendingRemovals().isEmpty());
    }

    @Test
    @DisplayName("a space made again with the remote reachable replaces its old self there at once")
    void recreatedSpaceReplacesItsOldSelfAtOnce() throws Exception {
        bareRemote();
        GitRuleStore a = instance("a");
        assertTrue(new RemoteSync(a).run().ok);
        WorkspaceId id = space("alice", "again");
        a.createWorkspace(id, "main", "main");
        Files.writeString(a.checkoutOf(id).resolve("dmn/x.dmn"), "old");
        a.commit(id, "old", "alice");
        away(quietly(() -> a.deleteWorkspace(id)));
        a.createWorkspace(id, "main", "release/2.0");
        assertEquals(a.sharedHead(id), there(Constants.R_HEADS + id.branch()).getName());
        assertTrue(a.gateway().pendingRemovals().isEmpty());
    }

    // --- 3: a first start with the remote away never makes up a history of its own -----------------

    @Test
    @DisplayName("with the remote unreachable at first start nothing is seeded; the clone is retried and history is shared")
    void unreachableFirstStartWaitsForTheClone() throws Exception {
        GitRuleStore late = instance("late"); // the remote does not exist yet
        assertFalse(late.shared().exists(), "no repository made up locally");
        Path legacy = root.resolve("legacy-dmn");
        Files.createDirectories(legacy);
        Files.writeString(legacy.resolve("old.dmn"), "<definitions/>");
        assertEquals(0, late.importLegacy(legacy, null), "remembered until there is a repository");
        RemoteSync sync = new RemoteSync(late);
        RemoteSync.Report waiting = sync.run();
        assertFalse(waiting.ok);
        assertTrue(waiting.error.startsWith("not connected"), waiting.error);
        assertFalse(late.shared().exists());

        bareRemote();
        GitRuleStore first = instance("first");
        assertTrue(new RemoteSync(first).run().ok);
        RemoteSync.Report connected = sync.run();
        assertTrue(connected.ok, connected.error);
        assertTrue(connected.diverged.isEmpty(), String.valueOf(connected.diverged));
        ObjectId main = there(Constants.R_HEADS + "main");
        assertEquals(main.getName(), late.resolve("refs/heads/main"), "one main, shared");
        assertEquals("<definitions/>", new String(late.readAt("refs/heads/main", "dmn/old.dmn"), StandardCharsets.UTF_8),
                "the remembered import happened once the clone worked");
        RevCommit tip;
        try (Repository r = Git.open(remote.toFile()).getRepository();
             org.eclipse.jgit.revwalk.RevWalk walk = new org.eclipse.jgit.revwalk.RevWalk(r)) {
            tip = walk.parseCommit(main);
            assertEquals(first.resolve("refs/heads/main"), tip.getParent(0).getName(), "on top of the remote's main");
        }
    }

    // --- 2: several branches move together, or the remote is not asked ----------------------------

    @Test
    @DisplayName("a landing chain on a remote without atomic push is refused whole; one branch alone still moves")
    void nonAtomicRemoteRefusesAChain() throws Exception {
        String gitPath = cGit();
        assumeTrue(gitPath != null, "needs C git on the PATH to stand in for a remote without atomic push");
        bareRemote();
        try (Repository r = Git.open(remote.toFile()).getRepository()) {
            StoredConfig config = r.getConfig();
            config.setBoolean("receive", null, "advertiseAtomic", false);
            config.save();
        }
        GitRuleStore a = instance("a");
        try (Repository main = Git.open(a.mainCheckout().toFile()).getRepository()) {
            StoredConfig config = main.getConfig();
            // Not JGit's own receive-pack but git's, which honours receive.advertiseAtomic.
            config.setString("remote", "origin", "receivepack", gitPath + " receive-pack");
            config.save();
        }
        RemoteSync sync = new RemoteSync(a);
        assertTrue(sync.run().ok);
        TestGate gate = new TestGate(a, new TestExecutionService());
        Releases releases = new Releases(a, sync, gate);
        Landing landing = new Landing(a, sync, gate);
        assertEquals("release/1.0", releases.openLine(null, "1.0", "alice").get("line"), "one branch alone moves");
        commitOn(a, "main", "main moves on");

        WorkspaceId fix = WorkspaceId.of(WorkspaceId.Kind.FEATURE, "alice", "fix");
        a.createWorkspace(fix, "release/1.0", "release/1.0");
        Files.writeString(a.checkoutOf(fix).resolve("dmn/pricing.dmn"), LifecycleTest.dmn("6%"));
        Files.writeString(a.checkoutOf(fix).resolve("yaml/pricing.yaml"), LifecycleTest.spec("6%"));
        a.commit(fix, "fix", "alice");
        String lineBefore = a.resolve("refs/heads/release/1.0");
        String mainBefore = a.resolve("refs/heads/main");

        Landing.Result result = landing.land(fix, null, null, true, "alice");
        assertEquals("MOVED", result.status);
        assertTrue(result.message.contains("atomic"), result.message);
        assertEquals(lineBefore, a.resolve("refs/heads/release/1.0"), "nothing moved here");
        assertEquals(mainBefore, a.resolve("refs/heads/main"));
        assertEquals(lineBefore, there(Constants.R_HEADS + "release/1.0").getName(), "nor there");
        assertEquals(mainBefore, there(Constants.R_HEADS + "main").getName());
    }

    private static String cGit() {
        for (String dir : System.getenv().getOrDefault("PATH", "").split(java.io.File.pathSeparator)) {
            Path git = Path.of(dir, "git");
            if (Files.isExecutable(git)) {
                return git.toString();
            }
        }
        return null;
    }
}
