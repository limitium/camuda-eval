package limitium.art.camunda.backend.controller;

import limitium.art.camunda.backend.assistant.AssistantProperties;
import limitium.art.camunda.backend.config.GitProperties;
import limitium.art.camunda.backend.config.IdentityFilter;
import limitium.art.camunda.backend.config.Role;
import limitium.art.camunda.backend.deploy.DeployProperties;
import limitium.art.camunda.backend.deploy.DeployService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What this instance is: which environment it serves, whether it authors at all, and who is asking.
 * The interface shapes itself from this rather than guessing, so a deployer instance never renders
 * an authoring control to begin with.
 */
@RestController
@RequestMapping("/api/app")
public class AppController {

    private final GitProperties git;
    private final AssistantProperties assistant;
    private final DeployProperties deploy;
    private final DeployService deploys;
    private final Role role;

    public AppController(GitProperties git, AssistantProperties assistant, DeployProperties deploy,
                         DeployService deploys, Role role) {
        this.git = git;
        this.assistant = assistant;
        this.deploy = deploy;
        this.deploys = deploys;
        this.role = role;
    }

    @GetMapping
    public Map<String, Object> describe(@RequestAttribute(IdentityFilter.USER) String user) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("user", user);
        body.put("env", deploy.getEnv());
        body.put("role", role.value());
        body.put("gitEnabled", git.isEnabled());
        body.put("mainBranch", git.getMainBranch());
        // What this instance actually allows, not what is configured: a deployer never publishes drafts.
        body.put("allowDraftPublish", deploys.draftsAllowed());
        body.put("assistant", assistant.isEnabled());
        return body;
    }
}
