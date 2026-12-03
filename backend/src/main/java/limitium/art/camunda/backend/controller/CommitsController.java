package limitium.art.camunda.backend.controller;

import limitium.art.camunda.backend.config.GitProperties;
import limitium.art.camunda.backend.deploy.DeployService;
import limitium.art.camunda.backend.git.GitRuleStore;
import limitium.art.camunda.backend.lifecycle.TestGate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Any commit, opened: its domains with their tables and tests exactly as they were, and their tests
 * run. The same way in for "what was deployed" — a deploy names its commit.
 *
 * <p>Read only, and needs no lock: a commit never changes.
 */
@RestController
@RequestMapping("/api/commit")
public class CommitsController {

    private final GitRuleStore store;
    private final GitProperties git;
    private final DeployService deploys;

    public CommitsController(GitRuleStore store, GitProperties git, DeployService deploys) {
        this.store = store;
        this.git = git;
        this.deploys = deploys;
    }

    @GetMapping
    public GitRuleStore.CommitInfo commit(@RequestParam String rev) throws IOException {
        requireGit();
        GitRuleStore.CommitInfo info = store.commitInfo(rev);
        if (info == null) {
            throw noSuchCommit(rev);
        }
        return info;
    }

    /** One domain at a commit: its table and its tests. */
    @GetMapping("/domain")
    public Map<String, Object> domain(@RequestParam String rev, @RequestParam String name) throws IOException {
        requireGit();
        String sha = store.resolve(rev);
        if (sha == null) {
            throw noSuchCommit(rev);
        }
        byte[] dmn = store.readAt(sha, "dmn/" + name + ".dmn");
        if (dmn == null) {
            throw ApiException.notFound("there is no domain " + name + " at " + sha.substring(0, 7));
        }
        byte[] yaml = store.readAt(sha, "yaml/" + name + ".yaml");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("commit", sha);
        body.put("name", name);
        body.put("dmn", new String(dmn, StandardCharsets.UTF_8));
        body.put("yaml", yaml == null ? "" : new String(yaml, StandardCharsets.UTF_8));
        return body;
    }

    /** Every domain's tests at a commit — exactly what a deploy of it runs first. */
    @PostMapping("/tests")
    public TestGate.Report tests(@RequestParam String rev) throws IOException {
        requireGit();
        return deploys.testsForDisplay(rev);
    }

    private void requireGit() {
        if (!git.isEnabled()) {
            throw ApiException.noGit();
        }
    }

    private static ApiException noSuchCommit(String rev) {
        return new ApiException("NO_SUCH_COMMIT", "there is no commit " + rev);
    }
}
