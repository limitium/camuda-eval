package limitium.art.camunda.backend.controller;

import limitium.art.camunda.backend.assistant.AssistantService;
import limitium.art.camunda.backend.config.IdentityFilter;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * The assistant, over HTTP: a question about the open screen, answered by {@link AssistantService}.
 * Refusals come back with their code — NOT_SET_UP and BUSY (503), NO_QUESTION (400), MODEL_FAILED
 * (502), MODEL_TIMEOUT (504) — as {@link ApiErrors} maps them.
 */
@RestController
@RequestMapping("/api/assistant")
public class AssistantController {

    private final AssistantService assistant;

    public AssistantController(AssistantService assistant) {
        this.assistant = assistant;
    }

    @PostMapping
    public Map<String, Object> ask(@RequestBody AssistantService.Ask request, @RequestAttribute(IdentityFilter.USER) String user) {
        return assistant.ask(request, user);
    }
}
