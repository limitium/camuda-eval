package limitium.art.camunda.backend.git;

import limitium.art.camunda.backend.config.GitProperties;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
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

/** One instance, no remote: what a commit takes, what tidying may touch, what an import builds on. */
class WorkSpacesTest {

    private Path root;
    private GitProperties properties;
    private GitRuleStore store;

    @BeforeEach
    void setUp() throws Exception {
        root = Path.of("build/tmp/work-spaces-test", String.valueOf(System.nanoTime()));
        properties = new GitProperties();
        properties.setEnabled(true);
        properties.setStaleAfterDays(30);
        store = new GitRuleStore(properties, root.resolve("ws"));
        store.initialise();
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    private WorkspaceId space(String name) throws Exception {
        WorkspaceId id = WorkspaceId.of(WorkspaceId.Kind.FEATURE, "alice", name);
        store.createWorkspace(id, "main", "main");
        return id;
    }

    private List<String> treeOf(String sha) throws Exception {
        List<String> paths = new ArrayList<>();
        try (RevWalk walk = new RevWalk(store.repository()); TreeWalk tree = new TreeWalk(store.repository())) {
            tree.addTree(walk.parseCommit(ObjectId.fromString(sha)).getTree());
            tree.setRecursive(true);
            while (tree.next()) {
                paths.add(tree.getPathString());
            }
        }
        return paths;
    }

    // --- 16: a commit takes the rule files, and only they make a space unsaved ------------------------

    @Test
    @DisplayName("stray and temporary files neither make a space unsaved nor get committed")
    void onlyRuleFilesCount() throws Exception {
        WorkspaceId id = space("stray");
        Path checkout = store.checkoutOf(id);
        Files.writeString(checkout.resolve("notes.txt"), "a stray file");
        Files.writeString(checkout.resolve("dmn/.pricing.dmn123.tmp"), "half a write");
        Files.writeString(checkout.resolve("yaml/readme.md"), "not a spec");
        assertFalse(store.isDirty(id));
        assertTrue(store.changes(id).isEmpty());
        assertFalse(store.describe(id).dirty, "so landing is not refused as unsaved");
        assertThrows(IllegalStateException.class, () -> store.commit(id, "nothing", "alice"), "and no empty commit is made");

        Files.writeString(checkout.resolve("dmn/pricing.dmn"), "<definitions/>");
        Files.writeString(checkout.resolve("yaml/pricing.yaml"), "tests: []\n");
        assertEquals(Map.of("dmn/pricing.dmn", "ADDED", "yaml/pricing.yaml", "ADDED"), store.changes(id));
        String sha = store.commit(id, "pricing", "alice");
        List<String> tree = treeOf(sha);
        assertTrue(tree.contains("dmn/pricing.dmn") && tree.contains("yaml/pricing.yaml"), String.valueOf(tree));
        assertFalse(tree.contains("notes.txt") || tree.contains("dmn/.pricing.dmn123.tmp") || tree.contains("yaml/readme.md"),
                String.valueOf(tree));
        assertFalse(store.isDirty(id), "saved, though the stray files are still there");

        Files.delete(checkout.resolve("yaml/pricing.yaml"));
        assertEquals(Map.of("yaml/pricing.yaml", "REMOVED"), store.changes(id));
        String removed = store.commit(id, "no spec", "alice");
        assertFalse(treeOf(removed).contains("yaml/pricing.yaml"), "a removal is committed too");
    }

    // --- 7: tidying acts on the branch, and never on a checkout holding a version the branch lacks ----

    @Test
    @DisplayName("a space whose checkout holds a commit its branch never got is blocked, and the plan names the branch's head")
    void unsharedCheckoutIsBlocked() throws Exception {
        WorkspaceId id = space("drifted");
        BranchCleanup cleanup = new BranchCleanup(store, properties);
        Instant later = Instant.now().plus(Duration.ofDays(60));
        BranchCleanup.Item idle = cleanup.plan(later).items.stream().filter(i -> i.id.equals(id.branch())).findFirst().orElseThrow();
        assertEquals(BranchCleanup.Action.REMOVE, idle.action);
        assertEquals(store.sharedHead(id), idle.head);

        try (Git git = Git.open(store.checkoutOf(id).toFile())) {
            Files.writeString(store.checkoutOf(id).resolve("dmn/x.dmn"), "only in the checkout");
            git.add().addFilepattern("dmn/x.dmn").call();
            git.commit().setMessage("never shared").call();
        }
        assertFalse(store.isDirty(id));
        BranchCleanup.Item blocked = cleanup.plan(later).items.stream().filter(i -> i.id.equals(id.branch())).findFirst().orElseThrow();
        assertEquals(BranchCleanup.Action.BLOCKED, blocked.action);
        assertEquals(BranchCleanup.Reason.UNSAVED_EDITS, blocked.reason);
        assertEquals(store.sharedHead(id), blocked.head, "the branch's head, not the checkout's");
        assertThrows(BranchCleanup.PlanChanged.class,
                () -> cleanup.apply(Collections.singletonMap(idle.id, idle.head), "bob", later));
        assertTrue(Files.exists(store.checkoutOf(id).resolve("dmn/x.dmn")), "nothing was removed");
    }

    @Test
    @DisplayName("an archive keeps the branch's commit, and removing a space compares its branch with the head shown")
    void archiveAndRemovalUseTheBranch() throws Exception {
        WorkspaceId id = space("stale");
        Files.writeString(store.checkoutOf(id).resolve("dmn/a.dmn"), "saved");
        String saved = store.commit(id, "saved", "alice");
        BranchCleanup cleanup = new BranchCleanup(store, properties);
        BranchCleanup.Item item = cleanup.plan(Instant.now().plus(Duration.ofDays(60))).items.stream()
                .filter(i -> i.id.equals(id.branch())).findFirst().orElseThrow();
        assertEquals(BranchCleanup.Action.ARCHIVE, item.action);
        assertEquals(saved, item.head);

        store.lock().lock();
        try {
            assertThrows(IllegalStateException.class,
                    () -> store.removeSpaceHere(id, ObjectId.fromString(store.resolve("refs/heads/main"))),
                    "a head other than the branch's removes nothing");
        } finally {
            store.lock().unlock();
        }
        assertEquals(saved, store.sharedHead(id));
        assertTrue(Files.exists(store.checkoutOf(id).resolve(Constants.DOT_GIT)));
    }

    // --- 10: an import is decided from main and built on main, never on a stale working tree ----------

    @Test
    @DisplayName("an import looks at main itself: rule files landed there (not in the stale checkout) mean nothing to import")
    void importDecidesFromMain() throws Exception {
        String main = landFile("dmn/pricing.dmn", "<definitions id=\"landed\"/>");
        assertFalse(Files.exists(store.mainCheckout().resolve("dmn/pricing.dmn")), "the main checkout never follows its branch");
        Path legacy = root.resolve("legacy");
        Files.createDirectories(legacy);
        Files.writeString(legacy.resolve("old.dmn"), "<definitions id=\"legacy\"/>");

        assertEquals(0, store.importLegacy(legacy, null));
        assertEquals(main, store.resolve("refs/heads/main"), "main did not move");
        assertNotNull(store.readAt("refs/heads/main", "dmn/pricing.dmn"), "and nothing landed was removed");
    }

    @Test
    @DisplayName("an import is one commit on top of main as it is, keeping everything main has")
    void importBuildsOnMain() throws Exception {
        String main = landFile("yaml/kept.yaml", "tests: []\n");
        Path legacyDmn = root.resolve("legacy-dmn");
        Path legacyYaml = root.resolve("legacy-yaml");
        Files.createDirectories(legacyDmn);
        Files.createDirectories(legacyYaml);
        Files.writeString(legacyDmn.resolve("old.dmn"), "<definitions id=\"legacy\"/>");
        Files.writeString(legacyYaml.resolve("old.yaml"), "tests: []\n");

        assertEquals(2, store.importLegacy(legacyDmn, legacyYaml));
        String imported = store.resolve("refs/heads/main");
        try (RevWalk walk = new RevWalk(store.repository())) {
            RevCommit commit = walk.parseCommit(ObjectId.fromString(imported));
            assertEquals(main, commit.getParent(0).getName());
        }
        assertEquals("tests: []\n", new String(store.readAt(imported, "yaml/kept.yaml"), StandardCharsets.UTF_8));
        assertEquals("<definitions id=\"legacy\"/>", new String(store.readAt(imported, "dmn/old.dmn"), StandardCharsets.UTF_8));
        assertTrue(Files.exists(legacyDmn.resolve("old.dmn")), "copied, never moved");
        assertEquals(0, store.importLegacy(legacyDmn, legacyYaml), "once");
    }

    /** Moves main the way a landing does — a ref update, the main checkout left behind — to a commit adding one file. */
    private String landFile(String path, String content) throws Exception {
        WorkspaceId id = WorkspaceId.of(WorkspaceId.Kind.FEATURE, "alice", "landed");
        store.createWorkspace(id, "main", "main");
        Files.writeString(store.checkoutOf(id).resolve(path), content);
        String sha = store.commit(id, "add " + path, "alice");
        RefTransaction.apply(store, List.of(new RefTransaction.Move(Constants.R_HEADS + "main",
                ObjectId.fromString(store.resolve("refs/heads/main")), ObjectId.fromString(sha))));
        return sha;
    }

    // --- 18: an unreadable server declaration is an overlap that cannot be ruled out -----------------

    @Test
    @DisplayName("another instance's unreadable declaration is reported as a possible overlap, so deploying is refused")
    void unreadableDeclarationIsUnknown() throws Exception {
        Instances instances = new Instances(store);
        try (ObjectInserter inserter = store.repository().newObjectInserter()) {
            ObjectId garbage = inserter.insert(Constants.OBJ_BLOB, "not json".getBytes(StandardCharsets.UTF_8));
            inserter.flush();
            RefUpdate update = store.repository().updateRef(Instances.PREFIX + "stg");
            update.setNewObjectId(garbage);
            assertEquals(RefUpdate.Result.NEW, update.update());
        }
        List<Instances.Overlap> overlaps = instances.overlaps("dev",
                List.of(Map.of("name", "pricing", "type", "kafka", "topic", "t", "where", "k:9092")));
        assertEquals(1, overlaps.size());
        assertTrue(overlaps.get(0).unknown);
        assertEquals("stg", overlaps.get(0).otherInstance);
        assertEquals("pricing", overlaps.get(0).server);
        assertEquals(List.of("stg"), instances.unreadable());
        assertTrue(instances.overlaps("stg", List.of(Map.of("name", "x"))).isEmpty(), "an instance's own record is not an overlap");
    }

    // --- 2: a refused move puts back what moved before it -----------------------------------------

    @Test
    @DisplayName("when one move of a transaction is refused, the moves already made are swapped back")
    void refusedMoveSwapsBack() throws Exception {
        String main = store.resolve("refs/heads/main");
        WorkspaceId id = space("undo");
        Files.writeString(store.checkoutOf(id).resolve("dmn/a.dmn"), "a");
        String head = store.commit(id, "a", "alice");
        ObjectId other = ObjectId.fromString(head);
        // The second move is refused (release/9 is not where it says); the first must be swapped back.
        RefTransaction.Refused refused = assertThrows(RefTransaction.Refused.class, () -> RefTransaction.apply(store, List.of(
                new RefTransaction.Move(Constants.R_HEADS + "main", ObjectId.fromString(main), other),
                new RefTransaction.Move(Constants.R_HEADS + "release/9.0", ObjectId.fromString(main), other))));
        assertEquals("MOVED", refused.code);
        assertEquals(main, store.resolve("refs/heads/main"), "swapped back");
        assertNull(store.resolve("refs/heads/release/9.0"));
    }
}
