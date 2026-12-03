package limitium.art.camunda.backend.git;

import limitium.art.camunda.backend.config.GitProperties;
import limitium.art.camunda.backend.git.GitRuleStore.Baseline;
import limitium.art.camunda.backend.git.GitRuleStore.Carry;
import limitium.art.camunda.backend.git.GitRuleStore.CommitInfo;
import limitium.art.camunda.backend.git.GitRuleStore.DomainChange;
import limitium.art.camunda.backend.git.GitRuleStore.History;
import limitium.art.camunda.backend.git.GitRuleStore.HistoryCommit;
import limitium.art.camunda.backend.git.GitRuleStore.HistoryLane;
import limitium.art.camunda.backend.git.GitRuleStore.LineSummary;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.revwalk.RevTag;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Reading the shared repository, never changing it: what new work can start from, the history graph,
 * a commit described, a space's landing, files at a revision. Nothing here takes a lock or touches a
 * working tree.
 */
final class HistoryReader {

    private static final int HISTORY_LIMIT = 5000;
    private static final java.util.regex.Pattern BRANCH_IN_MESSAGE =
            java.util.regex.Pattern.compile("\\b(feature|hotfix)/([\\w.-]+)/([\\w.-]+)");

    private final GitRuleStore store;
    private final SharedRepository shared;
    private final GitProperties properties;

    HistoryReader(GitRuleStore store, SharedRepository shared, GitProperties properties) {
        this.store = store;
        this.shared = shared;
        this.properties = properties;
    }

    static String time(RevCommit commit) {
        return Instant.ofEpochSecond(commit.getCommitTime()).toString();
    }

    static String shortName(String refName) {
        return refName.startsWith(Constants.R_HEADS) ? refName.substring(Constants.R_HEADS.length()) : refName;
    }

    // --- revisions --------------------------------------------------------------------------------

    String resolve(String revision) throws IOException {
        ObjectId id = shared.repository().resolve(revision + "^{commit}");
        return id == null ? null : id.getName();
    }

    boolean hasCommit(String sha) throws IOException {
        return shared.repository().resolve(sha) != null;
    }

    String mergeBase(String a, String b) throws IOException {
        Repository repository = shared.repository();
        ObjectId left = repository.resolve(a + "^{commit}");
        ObjectId right = repository.resolve(b + "^{commit}");
        if (left == null || right == null) {
            return null;
        }
        ObjectId base = SharedRepository.mergeBase(repository, left, right);
        return base == null ? null : base.getName();
    }

    String releaseBranchOf(String tag) throws IOException {
        Repository repository = shared.repository();
        Ref ref = repository.exactRef(Constants.R_TAGS + tag);
        if (ref == null) {
            return ReleaseNames.branchOfTag(tag, null);
        }
        try (RevWalk walk = new RevWalk(repository)) {
            RevObject object = walk.parseAny(ref.getObjectId());
            return ReleaseNames.branchOfTag(tag, object instanceof RevTag ? ((RevTag) object).getFullMessage() : null);
        }
    }

    byte[] readAt(String revision, String path) throws IOException {
        Repository repository = shared.repository();
        ObjectId resolved = repository.resolve(revision);
        if (resolved == null) {
            return null;
        }
        try (RevWalk walk = new RevWalk(repository)) {
            RevCommit commit = walk.parseCommit(resolved);
            try (TreeWalk treeWalk = TreeWalk.forPath(repository, path, commit.getTree())) {
                if (treeWalk == null) {
                    return null;
                }
                return repository.open(treeWalk.getObjectId(0)).getBytes();
            }
        }
    }

    List<String> filesAt(String revision, String dir) throws IOException {
        List<String> names = new ArrayList<>();
        Repository repository = shared.repository();
        ObjectId resolved = repository.resolve(revision + "^{commit}");
        if (resolved == null) {
            return names;
        }
        try (RevWalk walk = new RevWalk(repository)) {
            RevCommit commit = walk.parseCommit(resolved);
            try (TreeWalk tree = TreeWalk.forPath(repository, dir, commit.getTree())) {
                if (tree == null || !tree.isSubtree()) {
                    return names;
                }
                tree.enterSubtree();
                while (tree.next()) {
                    names.add(tree.getNameString());
                }
            }
        }
        return names;
    }

    // --- what new work starts from --------------------------------------------------------------

    List<Baseline> baselines() throws IOException, GitAPIException {
        List<Baseline> result = new ArrayList<>();
        Repository repository = shared.repository();
        Git git = Git.wrap(repository);
        String mainName = properties.getMainBranch();
        try (RevWalk walk = new RevWalk(repository)) {
            Map<String, List<RevCommit>> chains = new java.util.LinkedHashMap<>();
            for (Ref ref : git.branchList().call()) {
                String name = shortName(ref.getName());
                if (name.equals(mainName) || name.startsWith("release/")) {
                    chains.put(name, SharedRepository.firstParents(walk, walk.parseCommit(ref.getObjectId()), HISTORY_LIMIT));
                }
            }
            List<RevCommit> mainChain = chains.getOrDefault(mainName, Collections.<RevCommit>emptyList());
            java.util.Set<RevCommit> onMain = new java.util.HashSet<>(mainChain);

            for (Map.Entry<String, List<RevCommit>> entry : chains.entrySet()) {
                String name = entry.getKey();
                List<RevCommit> chain = entry.getValue();
                RevCommit tip = chain.get(0);
                boolean main = name.equals(mainName);
                RevCommit fork = main ? null : forkOf(chain, onMain);
                List<Carry> carried = main ? Collections.<Carry>emptyList()
                        : carries(name, chain, fork, chains, mainName, onMain);
                result.add(new Baseline(name, main ? "MAIN" : "LINE", null, time(tip),
                        tip.getShortMessage(), tip.getName(), fork, carried));
            }

            for (Ref ref : git.tagList().call()) {
                String tag = ref.getName().substring(Constants.R_TAGS.length());
                if (!ReleaseNames.isTag(tag)) {
                    continue;
                }
                ObjectId peeled = repository.getRefDatabase().peel(ref).getPeeledObjectId();
                RevCommit commit = walk.parseCommit(peeled != null ? peeled : ref.getObjectId());
                // A release's own notes and date say what it is; the commit under it may be older.
                RevObject tagged = walk.parseAny(ref.getObjectId());
                String notes = commit.getShortMessage();
                String when = time(commit);
                if (tagged instanceof RevTag) {
                    RevTag annotated = (RevTag) tagged;
                    notes = annotated.getShortMessage();
                    if (annotated.getTaggerIdent() != null) {
                        when = annotated.getTaggerIdent().getWhenAsInstant().toString();
                    }
                }
                RevCommit fork = forkOf(SharedRepository.firstParents(walk, commit, HISTORY_LIMIT), onMain);
                result.add(new Baseline(tag, "VERSION", ReleaseNames.branchOfTag(tag, tagged instanceof RevTag ? ((RevTag) tagged).getFullMessage() : null),
                        when, notes, commit.getName(), fork, Collections.<Carry>emptyList()));
            }
        }
        return result;
    }

    /** Starting points for a new space: the newest work, release lines (newest first), and every space. */
    List<Map<String, Object>> bases() throws IOException, GitAPIException {
        List<Map<String, Object>> result = new ArrayList<>();
        Repository repository = shared.repository();
        try (RevWalk walk = new RevWalk(repository)) {
            List<Ref> lines = new ArrayList<>();
            List<Ref> spaces = new ArrayList<>();
            Ref main = null;
            for (Ref ref : Git.wrap(repository).branchList().call()) {
                String name = shortName(ref.getName());
                if (name.equals(properties.getMainBranch())) {
                    main = ref;
                } else if (ReleaseNames.isBranch(name)) {
                    lines.add(ref);
                } else if (WorkspaceId.parse(name) != null) {
                    spaces.add(ref);
                }
            }
            // By version numbers, never as text: release/1.0.1 sorts between release/1.0 and release/1.1.
            lines.sort(Comparator.comparing((Ref r) -> ReleaseNames.branchKey(shortName(r.getName()))).reversed());
            List<Ref> ordered = new ArrayList<>();
            if (main != null) {
                ordered.add(main);
            }
            ordered.addAll(lines);
            ordered.addAll(spaces);
            for (Ref ref : ordered) {
                String name = shortName(ref.getName());
                RevCommit tip = walk.parseCommit(ref.getObjectId());
                Map<String, Object> b = new java.util.LinkedHashMap<>();
                WorkspaceId space = WorkspaceId.parse(name);
                b.put("ref", name);
                b.put("kind", space != null ? "SPACE" : name.equals(properties.getMainBranch()) ? "MAIN" : "LINE");
                b.put("tip", tip.getName());
                b.put("message", tip.getShortMessage());
                b.put("by", tip.getAuthorIdent().getName());
                b.put("when", time(tip));
                b.put("savedOn", GitRuleStore.savedOn(tip));
                if (space != null) {
                    b.put("owner", space.owner);
                    b.put("name", space.name);
                    String[] meta = shared.readSpaceMeta(space);
                    b.put("targetLine", meta == null ? properties.getMainBranch() : meta[1]);
                }
                result.add(b);
            }
        }
        return result;
    }

    // --- the history graph ------------------------------------------------------------------------

    History history(int limit, int days) throws IOException, GitAPIException {
        Instant cutoff = days > 0 ? Instant.now().minus(java.time.Duration.ofDays(days)) : Instant.EPOCH;
        boolean earlier = false;
        List<LineSummary> summaries = new ArrayList<>();
        List<HistoryCommit> result = new ArrayList<>();
        List<HistoryLane> laneList = new ArrayList<>();
        Repository repository = shared.repository();
        Git git = Git.wrap(repository);
        String mainName = properties.getMainBranch();
        try (RevWalk walk = new RevWalk(repository)) {
            Map<String, RevCommit> tips = new java.util.LinkedHashMap<>();
            Map<String, RevCommit> spaces = new java.util.LinkedHashMap<>();
            for (Ref ref : git.branchList().call()) {
                String name = shortName(ref.getName());
                if (name.equals(mainName) || name.startsWith("release/")) {
                    tips.put(name, walk.parseCommit(ref.getObjectId()));
                } else if (WorkspaceId.parse(name) != null) {
                    spaces.put(name, walk.parseCommit(ref.getObjectId()));
                }
            }
            Map<RevCommit, String> lanes = new java.util.HashMap<>();
            if (tips.containsKey(mainName)) {
                laneList.add(new HistoryLane(mainName, "MAIN", null, null, null));
                for (RevCommit c : SharedRepository.firstParents(walk, tips.get(mainName), HISTORY_LIMIT)) {
                    lanes.put(c, mainName);
                }
            }
            // Release branches oldest first, by their numbers: an older branch owns the commits it shares.
            List<Map.Entry<String, RevCommit>> releaseTips = new ArrayList<>(tips.entrySet());
            releaseTips.sort(Comparator.comparing((Map.Entry<String, RevCommit> e) -> ReleaseNames.branchKey(e.getKey())));
            for (Map.Entry<String, RevCommit> tip : releaseTips) {
                if (!tip.getKey().equals(mainName)) {
                    laneList.add(new HistoryLane(tip.getKey(), "LINE", null, null, null));
                    claim(walk, tip.getValue(), tip.getKey(), lanes);
                }
            }
            for (Map.Entry<String, RevCommit> space : spaces.entrySet()) {
                WorkspaceId id = WorkspaceId.parse(space.getKey());
                String target = store.hasBaselineMarker(id) ? store.baselineOf(id)[1] : null;
                laneList.add(new HistoryLane(space.getKey(), "SPACE", id.owner, id.name,
                        id.kind.name().toLowerCase(), target));
                claim(walk, space.getValue(), space.getKey(), lanes);
            }

            Map<RevCommit, List<Map<String, String>>> versions = new java.util.HashMap<>();
            java.util.Set<String> goneLines = new java.util.LinkedHashSet<>();
            for (Ref ref : git.tagList().call()) {
                String tag = ref.getName().substring(Constants.R_TAGS.length());
                if (!ReleaseNames.isTag(tag)) {
                    continue;
                }
                ObjectId peeled = repository.getRefDatabase().peel(ref).getPeeledObjectId();
                RevCommit commit = walk.parseCommit(peeled != null ? peeled : ref.getObjectId());
                RevObject tagged = walk.parseAny(ref.getObjectId());
                Map<String, String> version = new java.util.LinkedHashMap<>();
                version.put("ref", tag);
                version.put("notes", tagged instanceof RevTag
                        ? ((RevTag) tagged).getShortMessage() : commit.getShortMessage());
                version.put("line", ReleaseNames.branchOfTag(tag, tagged instanceof RevTag ? ((RevTag) tagged).getFullMessage() : null));
                versions.computeIfAbsent(commit, k -> new ArrayList<>()).add(version);
                if (!lanes.containsKey(commit)) {
                    lanes.put(commit, version.get("line"));
                    if (!tips.containsKey(version.get("line"))) {
                        goneLines.add(version.get("line"));
                    }
                }
            }
            for (String line : goneLines) {
                laneList.add(new HistoryLane(line, "LINE", null, null, null));
            }

            // Everything reachable, newest first, in an order a graph can be drawn in.
            walk.reset();
            walk.sort(org.eclipse.jgit.revwalk.RevSort.TOPO, true);
            walk.sort(org.eclipse.jgit.revwalk.RevSort.COMMIT_TIME_DESC, true);
            for (RevCommit tip : tips.values()) {
                walk.markStart(walk.parseCommit(tip));
            }
            for (RevCommit tip : spaces.values()) {
                walk.markStart(walk.parseCommit(tip));
            }
            // Main's and every open space's newest commit always show; a release line's need not —
            // an old line is reached through the line summaries, not by stretching the window.
            java.util.Set<RevCommit> tipCommits = new java.util.HashSet<>(spaces.values());
            if (tips.containsKey(mainName)) {
                tipCommits.add(tips.get(mainName));
            }
            List<RevCommit> ordered = new ArrayList<>();
            for (RevCommit commit : walk) {
                if (ordered.size() >= limit) {
                    earlier = true;
                    break;
                }
                if (Instant.ofEpochSecond(commit.getCommitTime()).isBefore(cutoff) && !tipCommits.contains(commit)) {
                    earlier = true;
                    continue;
                }
                ordered.add(commit);
            }

            // Every line in brief, including closed ones known only by their versions.
            Map<String, List<Map<String, String>>> versionsByLine = new TreeMap<>();
            for (Map.Entry<RevCommit, List<Map<String, String>>> entry : versions.entrySet()) {
                for (Map<String, String> v : entry.getValue()) {
                    Map<String, String> brief = new java.util.LinkedHashMap<>(v);
                    brief.put("when", time(entry.getKey()));
                    brief.put("sha", entry.getKey().getName());
                    versionsByLine.computeIfAbsent(v.get("line"), k -> new ArrayList<>()).add(brief);
                }
            }
            java.util.Set<String> lineIds = new java.util.TreeSet<>(versionsByLine.keySet());
            for (String tip : tips.keySet()) {
                if (!tip.equals(mainName)) {
                    lineIds.add(tip);
                }
            }
            for (String line : lineIds) {
                int landing = 0;
                for (HistoryLane lane : laneList) {
                    if ("SPACE".equals(lane.kind) && line.equals(lane.target)) {
                        landing++;
                    }
                }
                List<Map<String, String>> vs = versionsByLine.getOrDefault(line, new ArrayList<Map<String, String>>());
                vs.sort((a, b) -> b.get("when").compareTo(a.get("when")));
                RevCommit tip = tips.get(line);
                summaries.add(new LineSummary(line, tip != null,
                        tip != null ? time(tip) : (vs.isEmpty() ? null : vs.get(0).get("when")), vs, landing));
            }

            // Landed work: the incoming side of a merge that no lane has claimed yet.
            for (RevCommit commit : ordered) {
                if (commit.getParentCount() < 2 || lanes.containsKey(commit.getParent(1))) {
                    continue;
                }
                String laneId = "landed:" + commit.getName().substring(0, 7);
                java.util.regex.Matcher m = BRANCH_IN_MESSAGE.matcher(commit.getFullMessage());
                laneList.add(m.find()
                        ? new HistoryLane(laneId, "LANDED", m.group(2), m.group(3), m.group(1))
                        : new HistoryLane(laneId, "LANDED", commit.getAuthorIdent().getName(), null, null));
                claim(walk, commit.getParent(1), laneId, lanes);
            }

            Map<RevCommit, List<String>> tipNames = new java.util.HashMap<>();
            for (Map.Entry<String, RevCommit> tip : tips.entrySet()) {
                tipNames.computeIfAbsent(tip.getValue(), k -> new ArrayList<>()).add(tip.getKey());
            }
            for (Map.Entry<String, RevCommit> space : spaces.entrySet()) {
                tipNames.computeIfAbsent(space.getValue(), k -> new ArrayList<>()).add(space.getKey());
            }
            for (RevCommit commit : ordered) {
                String lane = lanes.get(commit);
                result.add(new HistoryCommit(commit, lane == null ? mainName : lane,
                        tipNames.getOrDefault(commit, Collections.<String>emptyList()),
                        versions.getOrDefault(commit, Collections.<Map<String, String>>emptyList())));
            }
        }
        return new History(laneList, result, summaries, days > 0 ? cutoff.toString() : null, earlier,
                properties.getKeepReleaseLines());
    }

    /** Gives a lane every commit of its own first-parent history not already someone else's. */
    private static void claim(RevWalk walk, RevCommit tip, String lane, Map<RevCommit, String> lanes)
            throws IOException {
        for (RevCommit c : SharedRepository.firstParents(walk, tip, HISTORY_LIMIT)) {
            if (lanes.containsKey(c)) {
                break;
            }
            lanes.put(c, lane);
        }
    }

    /** The first commit on a line's own history that is also on the newest work's own history. */
    private static RevCommit forkOf(List<RevCommit> chain, java.util.Set<RevCommit> onMain) {
        for (RevCommit commit : chain) {
            if (onMain.contains(commit)) {
                return commit;
            }
        }
        return null;
    }

    /** Merges elsewhere whose incoming side is this line's own work: its fixes carried forward. */
    private static List<Carry> carries(String name, List<RevCommit> chain, RevCommit fork,
                                       Map<String, List<RevCommit>> chains, String mainName,
                                       java.util.Set<RevCommit> onMain) {
        java.util.Set<RevCommit> own = new java.util.HashSet<>();
        for (RevCommit commit : chain) {
            if (commit.equals(fork)) {
                break;
            }
            own.add(commit);
        }
        List<Carry> carried = new ArrayList<>();
        for (Map.Entry<String, List<RevCommit>> other : chains.entrySet()) {
            if (other.getKey().equals(name)) {
                continue;
            }
            boolean otherIsMain = other.getKey().equals(mainName);
            for (RevCommit commit : other.getValue()) {
                // Another line's history before its cut is main's; count only what it did itself.
                if (!otherIsMain && onMain.contains(commit)) {
                    break;
                }
                if (commit.getParentCount() > 1 && own.contains(commit.getParent(1))) {
                    carried.add(new Carry(other.getKey(), commit.getName(), time(commit),
                            commit.getParent(1).getName()));
                }
            }
        }
        return carried;
    }

    // --- one commit described ------------------------------------------------------------------

    CommitInfo commitInfo(String revision) throws IOException {
        Repository repository = shared.repository();
        try (RevWalk walk = new RevWalk(repository)) {
            ObjectId resolved = repository.resolve(revision + "^{commit}");
            if (resolved == null) {
                return null;
            }
            RevCommit commit = walk.parseCommit(resolved);
            CommitInfo info = new CommitInfo();
            info.sha = commit.getName();
            info.shortSha = info.sha.substring(0, 7);
            info.message = commit.getFullMessage().trim();
            info.author = commit.getAuthorIdent().getName();
            info.when = time(commit);
            for (RevCommit parent : commit.getParents()) {
                info.parents.add(parent.getName());
            }
            for (Ref ref : repository.getRefDatabase().getRefs()) {
                if (!ref.getName().startsWith(Constants.R_TAGS) && !ref.getName().startsWith(Constants.R_HEADS)) {
                    continue;
                }
                ObjectId target = repository.getRefDatabase().peel(ref).getPeeledObjectId();
                if (target == null) {
                    target = ref.getObjectId();
                }
                if (!resolved.equals(target)) {
                    continue;
                }
                if (ref.getName().startsWith(Constants.R_TAGS)) {
                    info.versions.add(ref.getName().substring(Constants.R_TAGS.length()));
                } else {
                    info.tips.add(ref.getName().substring(Constants.R_HEADS.length()));
                }
            }
            for (String file : filesAt(info.sha, "dmn")) {
                if (file.endsWith(".dmn")) {
                    info.domains.add(file.substring(0, file.length() - 4));
                }
            }
            info.savedOn = GitRuleStore.savedOn(commit);
            info.changes = changesOf(repository, commit);
            return info;
        }
    }

    private static List<DomainChange> changesOf(Repository repository, RevCommit commit) throws IOException {
        Map<String, DomainChange> byDomain = new java.util.TreeMap<>();
        RevCommit parent = commit.getParentCount() > 0 ? commit.getParent(0) : null;
        try (RevWalk walk = new RevWalk(repository); TreeWalk tree = new TreeWalk(repository)) {
            if (parent != null) {
                tree.addTree(walk.parseCommit(parent).getTree());
            } else {
                tree.addTree(new org.eclipse.jgit.treewalk.EmptyTreeIterator());
            }
            tree.addTree(walk.parseCommit(commit).getTree());
            tree.setRecursive(true);
            tree.setFilter(org.eclipse.jgit.treewalk.filter.TreeFilter.ANY_DIFF);
            while (tree.next()) {
                String path = tree.getPathString();
                boolean dmn = path.startsWith("dmn/") && path.endsWith(".dmn");
                boolean yaml = path.startsWith("yaml/") && path.endsWith(".yaml");
                if (!dmn && !yaml) {
                    continue;
                }
                String domain = path.substring(dmn ? 4 : 5, path.length() - (dmn ? 4 : 5));
                DomainChange c = byDomain.computeIfAbsent(domain, d -> {
                    DomainChange x = new DomainChange();
                    x.domain = d;
                    x.kind = "CHANGED";
                    return x;
                });
                ObjectId before = tree.getObjectId(0);
                ObjectId after = tree.getObjectId(1);
                String oldText = before.equals(ObjectId.zeroId()) ? null : new String(repository.open(before).getBytes(), StandardCharsets.UTF_8);
                String newText = after.equals(ObjectId.zeroId()) ? null : new String(repository.open(after).getBytes(), StandardCharsets.UTF_8);
                if (dmn) {
                    if (oldText == null) {
                        c.kind = "ADDED";
                    } else if (newText == null) {
                        c.kind = "REMOVED";
                    }
                    c.tableChanged = true;
                    try {
                        limitium.art.camunda.evaluator.diff.DiffSummary sum = limitium.art.camunda.evaluator.diff.DmnDiffer.diff(
                                oldText == null ? RuleFiles.EMPTY_DMN : oldText, newText == null ? RuleFiles.EMPTY_DMN : newText).summary;
                        c.rulesAdded = sum.rulesAdded;
                        c.rulesRemoved = sum.rulesRemoved;
                        c.rulesChanged = sum.rulesChanged + sum.rulesMoved;
                        c.columnsChanged = sum.columnsAdded + sum.columnsRemoved + sum.columnsChanged;
                        c.tablesAdded = sum.decisionsAdded;
                        c.tablesRemoved = sum.decisionsRemoved;
                        c.hitPolicyChanged = sum.hitPolicyChanged;
                    } catch (RuntimeException e) {
                        // a table that does not read is still a changed file; the counts are just unknown
                    }
                } else {
                    c.testsChanged = true;
                    c.casesBefore = RuleFiles.cases(oldText);
                    c.casesAfter = RuleFiles.cases(newText);
                }
            }
        }
        return new ArrayList<>(byDomain.values());
    }

    // --- landing --------------------------------------------------------------------------------

    /**
     * The merge of this space's newest commit, if it has been merged: the commit on its line that
     * says "Merge <branch> into <line>" (or "Land <branch> into <line>", as older merges say) and holds
     * the space's head. Read from git, so a merge made on any instance counts. Null when not merged (or
     * merged, then committed again).
     */
    Map<String, String> landing(WorkspaceId id, String targetLine) throws IOException {
        Repository repository = shared.repository();
        ObjectId headId = shared.ref(Constants.R_HEADS + id.branch());
        if (headId == null) {
            return null;
        }
        String head = headId.getName();
        ObjectId line = repository.resolve(Constants.R_HEADS + (targetLine == null ? properties.getMainBranch() : targetLine));
        if (line == null) {
            return null;
        }
        if (!SharedRepository.isAncestor(repository, headId, line)) {
            return null;
        }
        try (RevWalk walk = new RevWalk(repository)) {
            walk.markStart(walk.parseCommit(line));
            walk.setRevFilter(org.eclipse.jgit.revwalk.filter.RevFilter.ONLY_MERGES);
            // New merges say "Merge <branch> into <line>"; ones made before the wording changed say "Land".
            String[] prefixes = {"Merge " + id.branch() + " into ", "Land " + id.branch() + " into "};
            int seen = 0;
            for (RevCommit c : walk) {
                if (++seen > 500) {
                    break;
                }
                String prefix = null;
                for (String p : prefixes) {
                    if (c.getShortMessage().startsWith(p)) {
                        prefix = p;
                    }
                }
                if (prefix != null && c.getParentCount() > 1 && c.getParent(1).getName().equals(head)) {
                    Map<String, String> landed = new java.util.LinkedHashMap<>();
                    landed.put("sha", c.getName());
                    landed.put("line", c.getShortMessage().substring(prefix.length()));
                    landed.put("by", c.getAuthorIdent().getName());
                    landed.put("at", time(c));
                    return landed;
                }
            }
        }
        return null;
    }

    /** Spaces with no checkout on this instance (made or last worked on elsewhere): each can be continued here. */
    List<Map<String, String>> spacesElsewhere() throws IOException, GitAPIException {
        List<Map<String, String>> result = new ArrayList<>();
        Repository repository = shared.repository();
        try (RevWalk walk = new RevWalk(repository)) {
            for (Ref ref : Git.wrap(repository).branchList().call()) {
                WorkspaceId id = WorkspaceId.parse(shortName(ref.getName()));
                if (id == null || store.hasCheckout(id)) {
                    continue;
                }
                RevCommit head = walk.parseCommit(ref.getObjectId());
                String[] meta = shared.readSpaceMeta(id);
                Map<String, String> space = new java.util.LinkedHashMap<>();
                space.put("id", id.branch());
                space.put("kind", id.kind.name());
                space.put("owner", id.owner);
                space.put("name", id.name);
                space.put("head", head.getName());
                space.put("lastMessage", head.getShortMessage());
                space.put("lastModifiedBy", head.getAuthorIdent().getName());
                space.put("lastModifiedAt", time(head));
                space.put("baseline", meta == null ? "" : meta[0]);
                space.put("targetLine", meta == null ? properties.getMainBranch() : meta[1]);
                space.put("savedOn", GitRuleStore.savedOn(head));
                result.add(space);
            }
        }
        return result;
    }
}
