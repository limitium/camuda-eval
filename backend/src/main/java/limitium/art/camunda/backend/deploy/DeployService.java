package limitium.art.camunda.backend.deploy;

import limitium.art.camunda.backend.git.GitRuleStore;
import limitium.art.camunda.backend.git.Instances;
import limitium.art.camunda.backend.git.ReleaseNames;
import limitium.art.camunda.backend.git.Workspace;
import limitium.art.camunda.backend.git.WorkspaceId;
import limitium.art.camunda.backend.lifecycle.TestGate;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Deploying to the applications this instance controls.
 *
 * <p>An application reads some rule files from its topic. Deploying a version to it publishes those files
 * at that version, after every test at that version passes, and stops any file it no longer reads.
 * What an application runs, and its history, are read back from its topic every time — never remembered.
 * Deploys are idempotent: redeploying repeats the last one.
 *
 * <p>Nothing is sent to a topic that is not set up as the rules need it (it exists, is compacted, has
 * one partition), nor to one another instance may also deploy to — including when that cannot be
 * checked.
 */
public class DeployService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DeployService.class);
    /** Topics read at once when listing; the rest wait their turn within the same deadline. */
    private static final int READERS = 8;

    public static class Refused extends RuntimeException {
        public final String code;
        public final Object details;

        Refused(String code, String message) {
            this(code, message, null);
        }

        Refused(String code, String message, Object details) {
            super(message);
            this.code = code;
            this.details = details;
        }
    }

    /** One application this instance deploys to. */
    public static class Application {
        public final String name;
        public final List<String> files;
        public final RuleTarget target;

        public Application(String name, List<String> files, RuleTarget target) {
            this.name = name;
            this.files = files == null || files.isEmpty() ? Arrays.asList(name) : files;
            this.target = target;
        }
    }

    /** Who else deploys to which of this instance's topics; or why that could not be read. */
    private static final class Exclusivity {
        final List<Instances.Overlap> overlaps;
        final String unknown;

        Exclusivity(List<Instances.Overlap> overlaps, String unknown) {
            this.overlaps = overlaps;
            this.unknown = unknown;
        }

        List<Instances.Overlap> of(Application d) {
            List<Instances.Overlap> mine = new ArrayList<>();
            for (Instances.Overlap o : overlaps) {
                if (o.server.equals(d.name)) {
                    mine.add(o);
                }
            }
            return mine;
        }
    }

    private final GitRuleStore store;
    private final List<Application> applications;
    private final TestGate gate;
    private final DeployProperties properties;
    private final boolean deployOnly;
    private final ConcurrentHashMap<String, ReentrantLock> deploying = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor readers;
    private volatile Instances instances;

    public DeployService(GitRuleStore store, List<Application> applications, TestGate gate, DeployProperties properties) {
        this(store, applications, gate, properties, false);
    }

    /** @param deployOnly a deploy-only instance never publishes a draft, whatever is configured */
    public DeployService(GitRuleStore store, List<Application> applications, TestGate gate, DeployProperties properties,
                         boolean deployOnly) {
        this.store = store;
        this.applications = applications;
        this.gate = gate;
        this.properties = properties;
        this.deployOnly = deployOnly;
        AtomicInteger threads = new AtomicInteger();
        this.readers = new ThreadPoolExecutor(READERS, READERS, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "topic-reader-" + threads.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        this.readers.allowCoreThreadTimeOut(true);
    }

    public void instances(Instances instances) {
        this.instances = instances;
    }

    /** Whether a work space's commit may be published here: configured so, and not a deploy-only instance. */
    public boolean draftsAllowed() {
        return properties.isAllowDraftPublish() && !deployOnly;
    }

    @Override
    public void close() {
        readers.shutdownNow();
    }

    /** What this instance declares to the others: each application's topic, never its credentials. */
    public List<Map<String, Object>> serversDeclared() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Application d : applications) {
            Map<String, Object> m = new LinkedHashMap<>(d.target.describe());
            m.put("name", d.name);
            list.add(m);
        }
        return list;
    }

    /** Read once per request: every application is checked against the same answer. */
    private Exclusivity exclusivity() {
        if (instances == null) {
            return new Exclusivity(Collections.emptyList(), null);
        }
        try {
            return new Exclusivity(instances.overlaps(properties.getEnv(), serversDeclared()), null);
        } catch (IOException e) {
            return new Exclusivity(Collections.emptyList(), plain(e));
        }
    }

    public Application find(String name) {
        for (Application d : applications) {
            if (d.name.equals(name)) {
                return d;
            }
        }
        throw new Refused("NO_SUCH_APPLICATION", "this instance controls no application called " + name);
    }

    // --- what runs ---------------------------------------------------------------------------

    /** Every application, with what it runs now, read back from its topic. */
    public List<Map<String, Object>> overview() {
        return states(applications);
    }

    /** One application: what it runs, and its deployment history. */
    public Map<String, Object> detail(String name) {
        Application d = find(name);
        Map<String, Object> body = state(d, exclusivity());
        try {
            body.put("history", deployments(d.target.history()));
        } catch (Exception e) {
            body.put("history", new ArrayList<>());
            body.put("historyError", plain(e));
        }
        return body;
    }

    /**
     * Every application's state, its topic read at once with the others, all within one deadline: a
     * broker that does not answer shows as not read instead of holding up the whole list.
     */
    private List<Map<String, Object>> states(List<Application> apps) {
        Exclusivity exclusivity = exclusivity();
        List<Future<Map<String, Object>>> reading = new ArrayList<>();
        for (Application d : apps) {
            reading.add(readers.submit(() -> state(d, exclusivity)));
        }
        int seconds = Math.max(1, properties.getOverviewDeadlineSeconds());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        List<Map<String, Object>> list = new ArrayList<>();
        for (int i = 0; i < apps.size(); i++) {
            Future<Map<String, Object>> future = reading.get(i);
            try {
                list.add(future.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
            } catch (TimeoutException e) {
                future.cancel(true);
                list.add(notRead(apps.get(i), "its topic did not answer within " + seconds + " s"));
            } catch (ExecutionException e) {
                list.add(notRead(apps.get(i), plain(e.getCause())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                list.add(notRead(apps.get(i), "interrupted"));
            }
        }
        return list;
    }

    private static Map<String, Object> notRead(Application d, String why) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("name", d.name);
        s.put("files", d.files);
        s.put("server", d.target.describe());
        s.put("ok", false);
        s.put("error", why);
        s.put("problems", new ArrayList<String>());
        return s;
    }

    private Map<String, Object> state(Application d, Exclusivity exclusivity) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("name", d.name);
        s.put("files", d.files);
        s.put("server", d.target.describe());
        List<String> problems = new ArrayList<>();
        try {
            RuleTarget.Held held = d.target.readBack();
            List<Envelope> running = new ArrayList<>();
            for (Envelope e : held.running.values()) {
                running.add(e.summary());
                if (e.env != null && !e.env.equals(properties.getEnv())) {
                    problems.add("it holds rules the " + e.env + " instance published; another instance writes to this topic");
                }
            }
            held.unreadable.forEach((key, why) -> problems.add("the record for " + key
                    + " cannot be read as rules (" + why + "); the next deploy replaces or stops it"));
            s.put("ok", true);
            s.put("running", running);
            Set<String> commits = new TreeSet<>();
            for (Envelope e : running) {
                commits.add(String.valueOf(e.commit));
            }
            Set<String> missing = new TreeSet<>(d.files);
            missing.removeAll(held.running.keySet());
            s.put("inStep", commits.size() <= 1 && (running.isEmpty() || missing.isEmpty()));
            s.put("version", running.isEmpty() ? null : running.get(0));
        } catch (Exception e) {
            s.put("ok", false);
            s.put("error", plain(e));
        }
        try {
            problems.addAll(d.target.check());
        } catch (Exception e) {
            // unreachable is reported above
        }
        if (exclusivity.unknown != null) {
            problems.add("whether another instance deploys to this topic could not be checked (" + exclusivity.unknown
                    + "); deploying is refused until it can be");
        }
        for (Instances.Overlap o : exclusivity.of(d)) {
            problems.add(o.unknown
                    ? "the " + o.otherInstance + " instance's declaration of its topics could not be read; deploying is refused until it can be"
                    : "the " + o.otherInstance + " instance deploys to this topic too (its application " + o.otherServer
                    + "); deploying is refused until each instance has topics of its own");
        }
        s.put("problems", problems);
        return s;
    }

    /**
     * The topic's records grouped into deployments, newest first: one publish of a version is one
     * entry, with the files it put there and the ones it stopped. A record that cannot be read is
     * left out (the application's problems name it).
     */
    static List<Map<String, Object>> deployments(List<RuleTarget.Published> records) {
        List<Map<String, Object>> groups = new ArrayList<>();
        Map<String, Object> current = null;
        String currentKey = null;
        for (RuleTarget.Published p : records) {
            if (p.unreadable != null) {
                continue;
            }
            Envelope e = p.envelope;
            String key = e == null ? currentKey : e.commit + "|" + e.publishedAt + "|" + e.publishedBy;
            if (current == null || !String.valueOf(key).equals(currentKey)) {
                current = new LinkedHashMap<>();
                current.put("at", e != null && e.publishedAt != null ? e.publishedAt : p.at);
                current.put("commit", e == null ? null : e.commit);
                current.put("release", e == null ? null : e.release);
                current.put("line", e == null ? null : e.line);
                current.put("workspace", e == null ? null : e.workspace);
                current.put("owner", e == null ? null : e.owner);
                current.put("baseline", e == null ? null : e.baseline);
                current.put("replaces", e == null ? null : e.replaces);
                current.put("by", e == null ? null : e.publishedBy);
                current.put("files", new ArrayList<String>());
                current.put("stopped", new ArrayList<String>());
                groups.add(current);
                currentKey = key;
            }
            @SuppressWarnings("unchecked")
            List<String> bucket = (List<String>) current.get(e == null ? "stopped" : "files");
            if (!bucket.contains(p.key)) {
                bucket.add(p.key);
            }
        }
        List<Map<String, Object>> newestFirst = new ArrayList<>(groups);
        Collections.reverse(newestFirst);
        return newestFirst;
    }

    // --- tests -------------------------------------------------------------------------------

    /** Every test at a commit, for showing: remembered per commit (deploys never use this). */
    public TestGate.Report testsForDisplay(String revision) throws IOException {
        try {
            return gate.runForDisplay(revision);
        } catch (TestGate.NoSuchCommit e) {
            throw new Refused("NO_SUCH_COMMIT", e.getMessage());
        }
    }

    public TestGate.Report testsAt(String revision) throws IOException {
        try {
            return gate.run(revision);
        } catch (TestGate.NoSuchCommit e) {
            throw new Refused("NO_SUCH_COMMIT", e.getMessage());
        }
    }

    // --- deploying ---------------------------------------------------------------------------

    public Map<String, Object> deployRelease(String application, String version, String by) throws IOException {
        if (version == null || !ReleaseNames.isTag(version)) {
            throw new Refused("NOT_A_VERSION", "only a release tag can be deployed");
        }
        String commit = store.resolve("refs/tags/" + version);
        if (commit == null) {
            throw new Refused("NO_SUCH_VERSION", "there is no tag " + version);
        }
        Envelope template = new Envelope();
        template.release = version;
        template.line = store.releaseBranchOf(version);
        return deploy(find(application), commit, template, by);
    }

    /** Publishes a space's saved version to one application, if this instance allows drafts. */
    public Map<String, Object> publishDraft(String application, String spaceId, String by) throws IOException, GitAPIException {
        if (!draftsAllowed()) {
            throw new Refused("DRAFT_PUBLISH_DISABLED", "drafts are not published from the " + properties.getEnv() + " instance");
        }
        WorkspaceId id = WorkspaceId.parse(spaceId);
        Workspace space = id == null ? null : findSpace(spaceId);
        if (space == null) {
            throw new Refused("NO_SUCH_SPACE", "no such space");
        }
        if (space.dirty) {
            throw new Refused("UNSAVED", "commit your changes first — only committed changes can run, so anyone can look them up");
        }
        String saved = store.sharedHead(id);
        if (saved == null || !saved.equals(space.head)) {
            throw new Refused("NOT_SAVED", "this copy is not the space's last commit; pull or commit first");
        }
        Envelope template = new Envelope();
        template.line = space.targetLine;
        template.workspace = spaceId;
        template.owner = space.owner;
        template.baseline = store.baselineOfSpace(id)[0];
        return deploy(find(application), saved, template, by);
    }

    /** For a space: every application, whether it reads a file the space changed, and what it runs now. */
    public List<Map<String, Object>> draftPreview(String spaceId) throws IOException, GitAPIException {
        WorkspaceId id = WorkspaceId.parse(spaceId);
        Workspace space = id == null ? null : findSpace(spaceId);
        if (space == null) {
            throw new Refused("NO_SUCH_SPACE", "no such space");
        }
        String baseCommit = store.resolve(store.baselineOfSpace(id)[0]);
        List<Map<String, Object>> result = states(applications);
        for (int i = 0; i < applications.size(); i++) {
            List<String> changed = new ArrayList<>();
            for (String file : applications.get(i).files) {
                byte[] now = store.readAt(space.head, "dmn/" + file + ".dmn");
                byte[] before = baseCommit == null ? null : store.readAt(baseCommit, "dmn/" + file + ".dmn");
                if (!Arrays.equals(now, before)) {
                    changed.add(file);
                }
            }
            result.get(i).put("changed", changed);
        }
        return result;
    }

    /** Publishes again exactly what the application's topic says it was last given. */
    public Map<String, Object> redeploy(String application, String by) throws IOException {
        Application d = find(application);
        Map<String, Object> last = lastDeployment(d, false);
        if (last == null) {
            throw new Refused("NOTHING_DEPLOYED", d.name + " has nothing deployed yet, so there is nothing to redeploy");
        }
        // A version is deployed as a version: through the tag, its record and every test, again.
        if (last.get("release") != null) {
            return deployRelease(application, (String) last.get("release"), by);
        }
        // What runs is a draft: only an instance that may publish drafts sends one again.
        if (!draftsAllowed()) {
            throw new Refused("NOT_A_VERSION", d.name + " runs a draft, and this instance deploys only release tags; deploy one");
        }
        Envelope template = new Envelope();
        template.line = (String) last.get("line");
        template.workspace = (String) last.get("workspace");
        template.owner = (String) last.get("owner");
        template.baseline = (String) last.get("baseline");
        return deploy(d, (String) last.get("commit"), template, by);
    }

    /**
     * Puts the application's release back, undoing a draft: the release the draft that runs displaced,
     * as its own record says. A topic's record of that release is compacted away once the draft
     * replaced it, so the topic's history is only the fallback, for drafts published before drafts
     * said what they replaced.
     */
    public Map<String, Object> restore(String application, String by) throws IOException {
        Application d = find(application);
        String release;
        try {
            release = displaced(d.target.readBack(), d.files);
        } catch (Exception e) {
            throw new Refused("UNREACHABLE", d.name + "'s topic could not be read: " + plain(e));
        }
        if (release == null) {
            Map<String, Object> last = lastDeployment(d, true);
            release = last == null ? null : (String) last.get("release");
        }
        if (release == null) {
            throw new Refused("NO_RELEASE", d.name + " has had no release deployed yet, so there is nothing to put back");
        }
        return deployRelease(application, release, by);
    }

    /**
     * The release a draft published now would displace: what runs, if it is a release; else the
     * release the draft that runs displaced, so a run of drafts keeps the one before them all.
     */
    static String displaced(RuleTarget.Held held, List<String> files) {
        for (String file : files) {
            Envelope e = held.running.get(file);
            if (e != null && e.release != null) {
                return e.release;
            }
        }
        for (String file : files) {
            Envelope e = held.running.get(file);
            if (e != null && e.replaces != null) {
                return e.replaces;
            }
        }
        return null;
    }

    private Map<String, Object> lastDeployment(Application d, boolean releaseOnly) {
        try {
            for (Map<String, Object> dep : deployments(d.target.history())) {
                if (dep.get("commit") != null && (!releaseOnly || dep.get("release") != null)) {
                    return dep;
                }
            }
        } catch (Exception e) {
            throw new Refused("UNREACHABLE", d.name + "'s topic could not be read: " + plain(e));
        }
        return null;
    }

    /**
     * The deploy itself: the application's own topic only, set up as the rules need it, every test
     * first, the files it reads at that version, and a stop for any file it no longer reads. A failed
     * publish is reported, never hidden: redeploying repeats it.
     */
    private Map<String, Object> deploy(Application d, String commit, Envelope template, String by) throws IOException {
        Exclusivity exclusivity = exclusivity();
        if (exclusivity.unknown != null) {
            throw new Refused("EXCLUSIVITY_UNKNOWN", "whether another instance deploys to " + d.name + "'s topic could not be checked ("
                    + exclusivity.unknown + "); nothing was deployed");
        }
        List<Instances.Overlap> shared = exclusivity.of(d);
        for (Instances.Overlap o : shared) {
            if (o.unknown) {
                throw new Refused("EXCLUSIVITY_UNKNOWN", "the " + o.otherInstance + " instance's declaration of its topics could not be read,"
                        + " so whether it deploys to " + d.name + "'s topic too is unknown; nothing was deployed");
            }
        }
        if (!shared.isEmpty()) {
            throw new Refused("NOT_EXCLUSIVE", "each instance deploys to topics of its own, and the " + shared.get(0).otherInstance
                    + " instance deploys to " + d.name + "'s topic too; nothing was deployed", shared);
        }
        ReentrantLock lock = deploying.computeIfAbsent(d.name, k -> new ReentrantLock());
        lock.lock();
        try {
            topicReady(d);
            TestGate.Report report = testsAt(commit);
            if (!report.passed && properties.isRequireTests()) {
                throw new Refused("TESTS_FAILED", report.failed + (report.failed == 1 ? " test fails" : " tests fail")
                        + " at " + commit.substring(0, 7) + "; nothing was deployed", report);
            }
            List<String> missing = new ArrayList<>();
            String now = Instant.now().toString();
            List<Envelope> envelopes = new ArrayList<>();
            for (String file : d.files) {
                byte[] dmn = store.readAt(commit, "dmn/" + file + ".dmn");
                if (dmn == null) {
                    missing.add(file);
                    continue;
                }
                Envelope e = new Envelope();
                e.name = file;
                e.dmnXml = new String(dmn, StandardCharsets.UTF_8);
                e.commit = commit;
                e.release = template.release;
                e.line = template.line;
                e.workspace = template.workspace;
                e.owner = template.owner;
                e.baseline = template.baseline;
                e.publishedAt = now;
                e.publishedBy = by;
                e.env = properties.getEnv();
                envelopes.add(e);
            }
            if (!missing.isEmpty()) {
                throw new Refused("MISSING_FILES", d.name + " reads " + String.join(", ", missing)
                        + ", which this commit does not have; nothing was deployed");
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("application", d.name);
            result.put("commit", commit);
            result.put("files", d.files);
            result.put("tests", report);
            try {
                RuleTarget.Held held = d.target.readBack();
                if (template.release == null) {
                    String replaces = displaced(held, d.files);
                    for (Envelope e : envelopes) {
                        e.replaces = replaces;
                    }
                }
                // Whatever the topic holds under a file this application no longer reads is stopped,
                // a record that cannot be read included.
                Set<String> stop = new LinkedHashSet<>(held.running.keySet());
                stop.addAll(held.unreadable.keySet());
                stop.removeAll(d.files);
                d.target.publish(envelopes, stop);
                result.put("complete", true);
                result.put("stopped", stop);
            } catch (Exception e) {
                log.warn("deploying to {} failed: {}", d.name, plain(e));
                result.put("complete", false);
                result.put("error", plain(e));
            }
            return result;
        } finally {
            lock.unlock();
        }
    }

    /** Refuses before anything is sent: a topic that is missing, not compacted or split would lose or reorder rules. */
    private void topicReady(Application d) {
        List<String> problems;
        try {
            problems = d.target.check();
        } catch (Exception e) {
            throw new Refused("UNREACHABLE", d.name + "'s topic could not be checked: " + plain(e) + "; nothing was deployed");
        }
        if (!problems.isEmpty()) {
            throw new Refused("TOPIC_NOT_READY", d.name + "'s topic is not ready: " + String.join("; ", problems)
                    + "; nothing was deployed", problems);
        }
    }

    private Workspace findSpace(String spaceId) throws IOException, GitAPIException {
        WorkspaceId id = WorkspaceId.parse(spaceId);
        if (id == null) {
            return null;
        }
        try {
            return store.describe(id);
        } catch (GitRuleStore.NoSuchSpace e) {
            return null;
        }
    }

    private static String plain(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t && (t.getMessage() == null || t instanceof ExecutionException)) {
            t = t.getCause();
        }
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }
}
