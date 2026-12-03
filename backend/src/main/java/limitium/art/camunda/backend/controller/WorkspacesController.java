package limitium.art.camunda.backend.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import limitium.art.camunda.backend.config.GitProperties;
import limitium.art.camunda.backend.config.IdentityFilter;
import limitium.art.camunda.backend.git.GitRuleStore;
import limitium.art.camunda.backend.git.RemoteSync;
import limitium.art.camunda.backend.git.Workspace;
import limitium.art.camunda.backend.git.WorkspaceId;
import limitium.art.camunda.backend.git.WorkspaceResolver;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.RefNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Working spaces: a branch plus its own checkout, owned by the caller.
 *
 * <p>The baseline chosen at creation decides everything else — a shipped tag makes a hotfix on that
 * tag's line, an open line or {@code main} makes a feature — so the caller is never asked twice.
 */
@RestController
@RequestMapping("/api/workspaces")
public class WorkspacesController {

    private static final Logger log = LoggerFactory.getLogger(WorkspacesController.class);

    private final GitRuleStore store;
    private final GitProperties properties;
    private final RemoteSync sync;
    private final WorkspaceResolver workspaces;
    private final ObjectMapper json;

    public WorkspacesController(GitRuleStore store, GitProperties properties, RemoteSync sync,
                                WorkspaceResolver workspaces, ObjectMapper json) {
        this.store = store;
        this.properties = properties;
        this.sync = sync;
        this.workspaces = workspaces;
        this.json = json;
    }

    public static class CreateRequest {
        public String name;
        /** What it starts from, at its newest commit: main, a release line, a version, or another space. */
        public String baseline;
        /** When the baseline is one commit: the branch it was picked on, which decides where the new space lands. */
        public String on;
    }

    public static class CommitRequest {
        public String message;
    }

    @GetMapping
    public List<Map<String, Object>> list() throws IOException, GitAPIException {
        if (!properties.isEnabled()) {
            return Collections.emptyList();
        }
        // Each with its saved state: the branch is the one place a space is written, so whether
        // this checkout matches it (saved), has unsaved changes, or is behind it is what matters.
        List<Map<String, Object>> list = new ArrayList<>();
        for (Workspace w : store.workspaces()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> row = json.convertValue(w, Map.class);
            WorkspaceId id = WorkspaceId.parse(w.id);
            row.put("saved", id == null ? null : store.savedState(id));
            list.add(row);
        }
        return list;
    }

    /**
     * What a new space can start from, each at its newest commit (fetched first): the newest work,
     * every release line, and every space of any instance.
     */
    @GetMapping("/bases")
    public Object bases() throws IOException, GitAPIException {
        if (!properties.isEnabled()) {
            return Collections.emptyList();
        }
        if (sync.enabled()) {
            sync.run();
        }
        return store.bases();
    }

    /** Continues a space here, from its saved version: it gets a checkout on this instance. */
    @PostMapping("/{kind}/{owner}/{name}/open")
    public Workspace open(@PathVariable String kind, @PathVariable String owner, @PathVariable String name)
            throws IOException, GitAPIException {
        return store.openWorkspace(space(kind, owner, name));
    }

    /** Spaces saved on another instance, with no checkout here yet: each can be opened here. */
    @GetMapping("/elsewhere")
    public Object elsewhere() throws IOException, GitAPIException {
        if (!properties.isEnabled()) {
            return Collections.emptyList();
        }
        return store.spacesElsewhere();
    }

    /** Everything a new working space can start from: main, each release line, each version. */
    @GetMapping("/baselines")
    public Object baselines() throws IOException, GitAPIException {
        if (!properties.isEnabled()) {
            return Collections.emptyList();
        }
        return store.baselines();
    }

    /** The shared history as a graph: every commit of main and the release lines, newest first. */
    @GetMapping("/history")
    public Object history(@RequestParam(defaultValue = "600") int limit, @RequestParam(defaultValue = "0") int days)
            throws IOException, GitAPIException {
        if (!properties.isEnabled()) {
            return Collections.emptyList();
        }
        return store.history(Math.max(1, Math.min(limit, 2000)), Math.max(0, days));
    }

    /** Files changed since the working space's last saved version. */
    @GetMapping("/{kind}/{owner}/{name}/changes")
    public Map<String, Object> changes(@PathVariable String kind, @PathVariable String owner,
                                       @PathVariable String name) throws IOException, GitAPIException {
        WorkspaceId id = space(kind, owner, name);
        if (!properties.isEnabled()) {
            throw ApiException.noGit();
        }
        workspaces.dmnDir(id.branch(), null); // 404 unless the space has a checkout here
        List<Map<String, String>> files = new ArrayList<>();
        store.changes(id).forEach((path, change) -> {
            Map<String, String> file = new LinkedHashMap<>();
            file.put("path", path);
            file.put("change", change);
            files.add(file);
        });
        return Collections.singletonMap("files", files);
    }

    /**
     * A file as it was at the working space's last saved version, so "what changes if I save this
     * version" can be shown as a rule-level diff. 404 when the file is new since then.
     */
    @GetMapping("/{kind}/{owner}/{name}/saved")
    public ResponseEntity<String> saved(@PathVariable String kind, @PathVariable String owner,
                                        @PathVariable String name, @RequestParam String path) throws IOException {
        WorkspaceId id = space(kind, owner, name);
        if (!properties.isEnabled()) {
            throw ApiException.noGit();
        }
        if (!(path.startsWith("dmn/") || path.startsWith("yaml/")) || path.contains("..")) {
            throw ApiException.badRequest("path must be a rule or test file");
        }
        byte[] content = store.readAt(id.branch(), path);
        if (content == null) {
            throw ApiException.notFound("not in the last commit");
        }
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_PLAIN)
                .body(new String(content, StandardCharsets.UTF_8));
    }

    @PostMapping
    public ResponseEntity<Workspace> create(@RequestBody CreateRequest request,
                                            @RequestAttribute(IdentityFilter.USER) String owner) throws IOException, GitAPIException {
        if (!properties.isEnabled()) {
            throw ApiException.noGit();
        }
        if (request == null || request.name == null || request.name.isBlank()) {
            throw ApiException.badRequest("name is required");
        }
        if (request.baseline == null || request.baseline.isBlank()) {
            throw ApiException.badRequest("baseline is required: pick what this builds on");
        }

        // Every git action starts from what every instance sees: the newest commit of what it builds on.
        if (sync.enabled()) {
            sync.run();
        }
        // A single commit picked on a branch builds like that branch, from that commit.
        String like = request.on != null && !request.on.isBlank() ? request.on : request.baseline;
        WorkspaceId from = WorkspaceId.parse(like);
        WorkspaceId.Kind kind = from != null ? from.kind : kindOf(request.baseline);
        WorkspaceId id;
        try {
            id = WorkspaceId.of(kind, owner, request.name);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }

        try {
            Workspace workspace;
            if (from != null) {
                // Built on another space: it lands where that one lands, and keeps its baseline.
                String[] fromBaseline = store.baselineOfSpace(from);
                workspace = store.createWorkspace(id, request.baseline, fromBaseline[0], fromBaseline[1]);
            } else {
                workspace = store.createWorkspace(id, request.baseline, request.baseline, targetLineOf(like));
            }
            return ResponseEntity.status(HttpStatus.CREATED).body(workspace);
        } catch (RefNotFoundException e) {
            throw new ApiException("NO_SUCH_SOURCE", "there is no " + request.baseline + " to start from");
        } catch (IllegalStateException e) {
            throw ApiException.conflict(e.getMessage());
        }
    }

    /** Only its owner removes a space: the branch names them, and the removal is logged with who did it. */
    @DeleteMapping("/{kind}/{owner}/{name}")
    public ResponseEntity<Void> delete(@PathVariable String kind, @PathVariable String owner, @PathVariable String name,
                                       @RequestAttribute(IdentityFilter.USER) String user) throws IOException, GitAPIException {
        WorkspaceId id = space(kind, owner, name);
        if (!ownedBy(id, user)) {
            throw new ApiException("NOT_OWNER", id.branch() + " belongs to " + id.owner + "; only they can delete it");
        }
        store.deleteWorkspace(id);
        log.info("{} deleted the work space {}", user, id.branch());
        return ResponseEntity.noContent().build();
    }

    /**
     * Commits and pushes. Publishing to an environment names this commit in its envelope, so the
     * push is not an optimisation — a sha nobody else can resolve is not provenance. Refused BEHIND
     * (409) when the space has a newer commit elsewhere, REMOTE_UNREACHABLE (503) when the shared
     * repository cannot be reached; the changes stay, uncommitted, either way.
     */
    @PostMapping("/{kind}/{owner}/{name}/commit")
    public Map<String, Object> commit(@PathVariable String kind, @PathVariable String owner,
                                      @PathVariable String name, @RequestBody CommitRequest request,
                                      @RequestAttribute(IdentityFilter.USER) String user) throws IOException, GitAPIException {
        WorkspaceId id = space(kind, owner, name);
        if (request == null || request.message == null || request.message.isBlank()) {
            throw ApiException.badRequest("a commit message is required");
        }
        if (sync.enabled()) {
            sync.run(); // a newer version saved elsewhere is found before saving, not after
        }
        String sha;
        try {
            sha = store.commit(id, request.message, user);
        } catch (IllegalStateException e) {
            throw ApiException.conflict(e.getMessage());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("commit", sha);
        body.put("shortCommit", sha.substring(0, Math.min(7, sha.length())));
        // Saved for everyone on this instance; other instances see it once it reaches the remote.
        body.put("notSent", store.notSentReason(id));
        return body;
    }

    private static WorkspaceId space(String kind, String owner, String name) {
        WorkspaceId id = WorkspaceId.parse(kind + "/" + owner + "/" + name);
        if (id == null) {
            throw new ApiException("NO_SUCH_SPACE", "no such working set");
        }
        return id;
    }

    /** The branch names its owner as made from their identity at creation; the caller's is made the same way. */
    private static boolean ownedBy(WorkspaceId id, String user) {
        try {
            return WorkspaceId.of(id.kind, user, id.name).owner.equals(id.owner);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * A shipped tag means fixing something already released, so it is a hotfix on that tag's line.
     * Anything else builds forward and is a feature.
     */
    private WorkspaceId.Kind kindOf(String baseline) {
        return baseline.startsWith("v") && baseline.length() > 1 && Character.isDigit(baseline.charAt(1))
                ? WorkspaceId.Kind.HOTFIX
                : WorkspaceId.Kind.FEATURE;
    }

    /** The line a working space lands on, from which the merge chain continues upward. */
    private String targetLineOf(String baseline) {
        if (baseline.startsWith("release/")) {
            return baseline;
        }
        if (kindOf(baseline) == WorkspaceId.Kind.HOTFIX) {
            try {
                String branch = store.releaseBranchOf(baseline);
                if (branch != null) {
                    return branch;
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return properties.getMainBranch();
    }
}
