package limitium.art.camunda.backend.controller;

import limitium.art.camunda.backend.config.GitProperties;
import limitium.art.camunda.backend.config.IdentityFilter;
import limitium.art.camunda.backend.config.Role;
import limitium.art.camunda.backend.git.BranchCleanup;
import limitium.art.camunda.backend.git.RemoteSync;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tidying old spaces and release lines. The plan is read first and shown; applying names each item
 * with the head that was shown, and is refused whole (PLAN_CHANGED, with the fresh plan) if anything
 * moved since. See {@link BranchCleanup} for what may be removed, what is archived and what is never
 * touched.
 */
@RestController
@RequestMapping("/api/cleanup")
public class CleanupController {

    private final BranchCleanup cleanup;
    private final GitProperties properties;
    private final RemoteSync sync;
    private final Role role;

    public CleanupController(BranchCleanup cleanup, GitProperties properties, RemoteSync sync, Role role) {
        this.cleanup = cleanup;
        this.properties = properties;
        this.sync = sync;
        this.role = role;
    }

    public static class ApplyRequest {
        /** id → the head the caller was shown for it. */
        public Map<String, String> items;
    }

    public static class RestoreRequest {
        public String ref;
    }

    @GetMapping
    public Map<String, Object> plan() throws Exception {
        if (!properties.isEnabled()) {
            throw new ApiException("NO_GIT", "this instance keeps no git history, so there is nothing to tidy");
        }
        if (sync.enabled()) {
            sync.run(); // tidy against what every instance sees
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("plan", cleanup.plan());
        body.put("archived", cleanup.archived());
        return body;
    }

    @PostMapping("/apply")
    public Map<String, Object> apply(@RequestBody ApplyRequest request, @RequestAttribute(IdentityFilter.USER) String user) throws Exception {
        authorOnly();
        if (request == null || request.items == null || request.items.isEmpty()) {
            throw ApiException.badRequest("choose what to tidy");
        }
        List<String> done = cleanup.apply(request.items, user);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("done", done);
        body.put("plan", cleanup.plan());
        body.put("archived", cleanup.archived());
        return body;
    }

    @PostMapping("/restore")
    public Object restore(@RequestBody RestoreRequest request) throws Exception {
        authorOnly();
        try {
            return cleanup.restore(request.ref);
        } catch (IllegalArgumentException e) {
            throw ApiException.notFound(e.getMessage());
        } catch (IllegalStateException e) {
            throw ApiException.conflict(e.getMessage());
        }
    }

    /** A deploy-only instance changes nothing in the history. */
    private void authorOnly() {
        if (!properties.isEnabled()) {
            throw ApiException.noGit();
        }
        if (role.deploysOnly()) {
            throw ApiException.deployOnly("this instance only deploys");
        }
    }
}
