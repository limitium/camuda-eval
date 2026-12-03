package limitium.art.camunda.backend.controller;

import limitium.art.camunda.backend.config.GitProperties;
import limitium.art.camunda.backend.config.IdentityFilter;
import limitium.art.camunda.backend.config.Role;
import limitium.art.camunda.backend.git.Landing;
import limitium.art.camunda.backend.git.Releases;
import limitium.art.camunda.backend.git.WorkspaceId;
import limitium.art.camunda.evaluator.diff.Resolution;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Release lines, versions, and landing. Authoring instances only: a deploy-only instance never
 * moves a line or makes a version. Refusals (a line moved, tests fail, a version is taken) come back
 * with their code, as {@link ApiErrors} says.
 */
@RestController
@RequestMapping("/api/lifecycle")
public class LifecycleController {

    private final Releases releases;
    private final Landing landing;
    private final GitProperties git;
    private final Role role;

    public LifecycleController(Releases releases, Landing landing, GitProperties git, Role role) {
        this.releases = releases;
        this.landing = landing;
        this.git = git;
        this.role = role;
    }

    public static class ReleaseRequest {
        public String line;
        public String notes;
        /** Run the tests and say what would be made; change nothing. */
        public boolean check;
        /** The commit to tag; the branch's newest when absent. */
        public String at;
        /** The tag, vX.Y.Z; the suggested next one when absent. */
        public String version;
    }

    public static class OpenLineRequest {
        /** The commit it starts at; main's newest when absent. */
        public String at;
        /** "X.Y" or "X.Y.Z"; the suggested number when absent. */
        public String number;
        /** The branch the commit was picked on: main, or the release branch it is created from. */
        public String from;
    }

    public static class LandRequest {
        /** Answers by conflict id: OURS (keep the line's), THEIRS (take what comes in), BOTH. */
        public Map<String, String> resolutions;
        /** Each line's commit as last shown; landing is refused (MOVED) if any has moved. */
        public Map<String, String> tips;
        public boolean apply;
    }

    public static class PullRequest {
        /** A line, a version, or another space (of any instance). */
        public String from;
        public Map<String, String> resolutions;
        /** The space's commit as last shown; refused (MOVED) if it was saved again meanwhile. */
        public String head;
        public boolean apply;
    }

    public static class RefreshRequest {
        public Map<String, String> resolutions;
        public boolean apply;
    }

    public static class CarryRequest {
        public String line;
        public Map<String, String> resolutions;
        public Map<String, String> tips;
        public boolean apply;
    }

    /** Brings another branch into a space, through the same answers as landing. */
    @PostMapping("/pull/{kind}/{owner}/{name}")
    public Landing.Result pull(@PathVariable String kind, @PathVariable String owner, @PathVariable String name,
                               @RequestBody PullRequest request, @RequestAttribute(IdentityFilter.USER) String user) throws Exception {
        authorOnly();
        WorkspaceId id = WorkspaceId.parse(kind + "/" + owner + "/" + name);
        if (id == null || request == null || request.from == null) {
            throw ApiException.badRequest("say which space and what to merge from");
        }
        return landing.pull(id, request.from, answers(request.resolutions), request.head, request.apply, user);
    }

    /** Brings this checkout up to the space's newest saved version, keeping unsaved changes (merged). */
    @PostMapping("/refresh/{kind}/{owner}/{name}")
    public Landing.Result refresh(@PathVariable String kind, @PathVariable String owner, @PathVariable String name,
                                  @RequestBody(required = false) RefreshRequest request,
                                  @RequestAttribute(IdentityFilter.USER) String user) throws Exception {
        authorOnly();
        WorkspaceId id = space(kind, owner, name);
        RefreshRequest r = request == null ? new RefreshRequest() : request;
        return landing.refresh(id, answers(r.resolutions), r.apply, user);
    }

    @GetMapping("/lines")
    public List<Releases.Line> lines() throws IOException {
        if (!git.isEnabled()) {
            throw ApiException.noGit();
        }
        return releases.lines();
    }

    @PostMapping("/release")
    public Map<String, Object> release(@RequestBody ReleaseRequest request, @RequestAttribute(IdentityFilter.USER) String user) throws IOException {
        authorOnly();
        return releases.release(request.line, request.at, request.version, request.notes, user, request.check);
    }

    /** Carries a release line forward into every newer line and main, like a landing (with apply, lands it). */
    @PostMapping("/carry")
    public Landing.Result carry(@RequestBody CarryRequest request, @RequestAttribute(IdentityFilter.USER) String user) throws Exception {
        authorOnly();
        return landing.carryForward(request.line, answers(request.resolutions), request.tips, request.apply, user);
    }

    /** Opens a release line at a commit of main. */
    @PostMapping("/lines/open")
    public Map<String, Object> openLine(@RequestBody OpenLineRequest request, @RequestAttribute(IdentityFilter.USER) String user) throws IOException {
        authorOnly();
        return releases.openLine(request.at, request.number, request.from, user);
    }

    /** Computes the whole chain (and lands it, with {@code apply}); 200 either way, the status says which. */
    @PostMapping("/land/{kind}/{owner}/{name}")
    public Landing.Result land(@PathVariable String kind, @PathVariable String owner, @PathVariable String name,
                               @RequestBody(required = false) LandRequest request,
                               @RequestAttribute(IdentityFilter.USER) String user) throws Exception {
        authorOnly();
        WorkspaceId id = space(kind, owner, name);
        LandRequest r = request == null ? new LandRequest() : request;
        return landing.land(id, answers(r.resolutions), r.tips, r.apply, user);
    }

    private static WorkspaceId space(String kind, String owner, String name) {
        WorkspaceId id = WorkspaceId.parse(kind + "/" + owner + "/" + name);
        if (id == null) {
            throw new ApiException("NO_SUCH_SPACE", "no such working set");
        }
        return id;
    }

    private static Map<String, Resolution> answers(Map<String, String> raw) {
        Map<String, Resolution> answers = new LinkedHashMap<>();
        if (raw != null) {
            for (Map.Entry<String, String> e : raw.entrySet()) {
                try {
                    answers.put(e.getKey(), Resolution.valueOf(e.getValue()));
                } catch (IllegalArgumentException | NullPointerException ignored) {
                    // an answer this version does not know is simply not an answer
                }
            }
        }
        return answers;
    }

    private void authorOnly() {
        if (!git.isEnabled()) {
            throw ApiException.noGit();
        }
        if (role.deploysOnly()) {
            throw ApiException.deployOnly("this instance deploys only; branches and tags are made on an authoring instance");
        }
    }
}
