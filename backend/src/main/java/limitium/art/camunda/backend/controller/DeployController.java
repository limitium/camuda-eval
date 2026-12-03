package limitium.art.camunda.backend.controller;

import limitium.art.camunda.backend.config.GitProperties;
import limitium.art.camunda.backend.config.IdentityFilter;
import limitium.art.camunda.backend.deploy.DeployProperties;
import limitium.art.camunda.backend.deploy.DeployService;
import limitium.art.camunda.backend.git.RemoteSync;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The applications this instance controls: what each runs and its history, read back from
 * its topic; deploying, redeploying, putting a release back, and publishing a draft.
 *
 * <p>A deploy whose publish failed is still 200 with {@code complete: false} and the reason: the
 * tests ran and the request was valid, and the screen says the topic did not take it (redeploying
 * repeats it). Refusals — nothing was sent — are errors, with their code.
 */
@RestController
@RequestMapping("/api/applications")
public class DeployController {

    private final DeployService deploys;
    private final GitProperties git;
    private final RemoteSync sync;
    private final DeployProperties deploy;

    public DeployController(DeployService deploys, GitProperties git, DeployProperties deploy, RemoteSync sync) {
        this.deploys = deploys;
        this.git = git;
        this.deploy = deploy;
        this.sync = sync;
    }

    public static class DeployRequest {
        public String release;
    }

    public static class DraftRequest {
        public String workspace;
        /** The caller has been told this replaces what the domain runs, for everyone. */
        public boolean confirm;
    }

    @GetMapping
    public Map<String, Object> list() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("env", deploy.getEnv());
        body.put("allowDraftPublish", deploys.draftsAllowed());
        body.put("applications", deploys.overview());
        return body;
    }

    @GetMapping("/{name}")
    public Map<String, Object> detail(@PathVariable String name) {
        requireGit();
        return deploys.detail(name);
    }

    @PostMapping("/{name}/deploy")
    public Map<String, Object> deploy(@PathVariable String name, @RequestBody DeployRequest request,
                                      @RequestAttribute(IdentityFilter.USER) String user) throws IOException {
        requireGit();
        if (sync.enabled()) {
            sync.run(); // a version made on another instance may have just arrived
        }
        return deploys.deployRelease(name, request == null ? null : request.release, user);
    }

    @PostMapping("/{name}/redeploy")
    public Map<String, Object> redeploy(@PathVariable String name, @RequestAttribute(IdentityFilter.USER) String user) throws IOException {
        requireGit();
        return deploys.redeploy(name, user);
    }

    @PostMapping("/{name}/restore")
    public Map<String, Object> restore(@PathVariable String name, @RequestAttribute(IdentityFilter.USER) String user) throws IOException {
        requireGit();
        return deploys.restore(name, user);
    }

    /** Refused (DRAFT_PUBLISH_DISABLED) wherever drafts are not allowed, a deploy-only instance always. */
    @PostMapping("/{name}/draft")
    public Map<String, Object> draft(@PathVariable String name, @RequestBody DraftRequest request,
                                     @RequestAttribute(IdentityFilter.USER) String user) throws IOException, GitAPIException {
        requireGit();
        if (request == null || !request.confirm) {
            throw ApiException.badRequest("publishing a draft replaces what " + name + " runs for everyone; confirm it");
        }
        return deploys.publishDraft(name, request.workspace, user);
    }

    /** For a space: every application, and which of the files it reads the space changed. */
    @GetMapping("/draft-preview")
    public List<Map<String, Object>> draftPreview(@RequestParam String workspace) throws IOException, GitAPIException {
        requireGit();
        return deploys.draftPreview(workspace);
    }

    private void requireGit() {
        if (!git.isEnabled()) {
            throw ApiException.noGit();
        }
    }
}
