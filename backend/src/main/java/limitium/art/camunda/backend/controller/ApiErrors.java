package limitium.art.camunda.backend.controller;

import limitium.art.camunda.backend.assistant.AssistantService;
import limitium.art.camunda.backend.assistant.ChatModel;
import limitium.art.camunda.backend.config.BodyLimitFilter;
import limitium.art.camunda.backend.config.ErrorBody;
import limitium.art.camunda.backend.deploy.DeployService;
import limitium.art.camunda.backend.git.BranchCleanup;
import limitium.art.camunda.backend.git.GitRuleStore;
import limitium.art.camunda.backend.git.Landing;
import limitium.art.camunda.backend.git.Releases;
import limitium.art.camunda.backend.lifecycle.TestGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.util.Map;

import static java.util.Map.entry;

/**
 * Every API error, in one shape: {@code {"code": "...", "error": "..."}}, plus what a screen needs to
 * act on it ({@code details}: the failing tests; {@code plan}: the fresh tidy-up plan). The status
 * comes from the code, in one table, so the same refusal is the same status wherever it is raised.
 * Spring's own failures (a bad parameter, an unknown path, a {@code ResponseStatusException}) are
 * answered in the same shape, with the status's name as their code.
 */
@RestControllerAdvice
public class ApiErrors extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

    /**
     * The status of each refusal code. A code not listed and not a status's own name is a conflict with
     * the current state — tests fail, something moved, a branch is behind, a topic is not ready — 409.
     */
    private static final Map<String, HttpStatus> STATUS = Map.ofEntries(
            // the request itself is wrong
            entry("NOT_A_VERSION", HttpStatus.BAD_REQUEST),
            entry("BAD_VERSION", HttpStatus.BAD_REQUEST),
            entry("BAD_NUMBER", HttpStatus.BAD_REQUEST),
            entry("NO_QUESTION", HttpStatus.BAD_REQUEST),
            // not for this caller, or not on this instance
            entry("CSRF", HttpStatus.FORBIDDEN),
            entry("DEPLOY_ONLY", HttpStatus.FORBIDDEN),
            entry("DRAFT_PUBLISH_DISABLED", HttpStatus.FORBIDDEN),
            entry("NOT_OWNER", HttpStatus.FORBIDDEN),
            // what it names is not there
            entry("NO_GIT", HttpStatus.NOT_FOUND),
            entry("NO_SUCH_APPLICATION", HttpStatus.NOT_FOUND),
            entry("NO_SUCH_VERSION", HttpStatus.NOT_FOUND),
            entry("NO_SUCH_SPACE", HttpStatus.NOT_FOUND),
            entry("NO_SUCH_COMMIT", HttpStatus.NOT_FOUND),
            entry("NO_SUCH_LINE", HttpStatus.NOT_FOUND),
            entry("NO_SUCH_SOURCE", HttpStatus.NOT_FOUND),
            entry("NO_SUCH_RUN", HttpStatus.NOT_FOUND),
            entry("NO_LINE", HttpStatus.NOT_FOUND),
            // something this server depends on is not answering
            entry("UNREACHABLE", HttpStatus.SERVICE_UNAVAILABLE),
            entry("REMOTE_UNREACHABLE", HttpStatus.SERVICE_UNAVAILABLE),
            entry("NOT_SET_UP", HttpStatus.SERVICE_UNAVAILABLE),
            entry("BUSY", HttpStatus.SERVICE_UNAVAILABLE),
            entry("MODEL_FAILED", HttpStatus.BAD_GATEWAY),
            entry("MODEL_TIMEOUT", HttpStatus.GATEWAY_TIMEOUT),
            entry("FAILED", HttpStatus.INTERNAL_SERVER_ERROR));

    public static HttpStatus statusOf(String code) {
        HttpStatus listed = STATUS.get(code);
        if (listed != null) {
            return listed;
        }
        for (HttpStatus status : HttpStatus.values()) {
            if (status.name().equals(code)) {
                return status;
            }
        }
        return HttpStatus.CONFLICT;
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> refused(ApiException e) {
        ResponseEntity<Map<String, Object>> response = respond(e.code, e.getMessage(), null);
        response.getBody().putAll(e.extra);
        return response;
    }

    @ExceptionHandler(DeployService.Refused.class)
    public ResponseEntity<Map<String, Object>> deployRefused(DeployService.Refused e) {
        return respond(e.code, e.getMessage(), e.details);
    }

    @ExceptionHandler(Releases.Refused.class)
    public ResponseEntity<Map<String, Object>> releaseRefused(Releases.Refused e) {
        return respond(e.code, e.getMessage(), e.details);
    }

    @ExceptionHandler(Landing.Refused.class)
    public ResponseEntity<Map<String, Object>> landingRefused(Landing.Refused e) {
        return respond(e.code, e.getMessage(), null);
    }

    @ExceptionHandler(GitRuleStore.NoSuchSpace.class)
    public ResponseEntity<Map<String, Object>> noSuchSpace(GitRuleStore.NoSuchSpace e) {
        return respond("NO_SUCH_SPACE", e.getMessage(), null);
    }

    @ExceptionHandler(TestGate.NoSuchCommit.class)
    public ResponseEntity<Map<String, Object>> noSuchCommit(TestGate.NoSuchCommit e) {
        return respond("NO_SUCH_COMMIT", e.getMessage(), null);
    }

    /** BEHIND (someone committed first) is a conflict; REMOTE_UNREACHABLE is the remote's fault. */
    @ExceptionHandler(GitRuleStore.NotSaved.class)
    public ResponseEntity<Map<String, Object>> notSaved(GitRuleStore.NotSaved e) {
        return respond(e.code, e.getMessage(), null);
    }

    /** Refused whole, with the plan as it is now, so the screen shows what changed. */
    @ExceptionHandler(BranchCleanup.PlanChanged.class)
    public ResponseEntity<Map<String, Object>> planChanged(BranchCleanup.PlanChanged e) {
        ResponseEntity<Map<String, Object>> response = respond("PLAN_CHANGED", e.getMessage(), null);
        response.getBody().put("plan", e.plan);
        return response;
    }

    @ExceptionHandler(AssistantService.Refused.class)
    public ResponseEntity<Map<String, Object>> assistantRefused(AssistantService.Refused e) {
        return respond(e.code, e.getMessage(), null);
    }

    @ExceptionHandler(ChatModel.Failed.class)
    public ResponseEntity<Map<String, Object>> modelFailed(ChatModel.Failed e) {
        return respond(e instanceof ChatModel.OutOfTime ? "MODEL_TIMEOUT" : "MODEL_FAILED",
                "the assistant did not answer: " + e.getMessage(), null);
    }

    /** Anything else is this server's fault: said as it is, and logged with its stack. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> failed(Exception e) {
        log.error("request failed: {}", e.toString(), e);
        return respond("FAILED", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), null);
    }

    /** Spring MVC's own failures, and every {@link ResponseStatusException}, in the same shape. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode statusCode, WebRequest request) {
        HttpStatus status = HttpStatus.resolve(statusCode.value());
        if (status == null) {
            status = HttpStatus.INTERNAL_SERVER_ERROR;
        }
        String message;
        BodyLimitFilter.TooLarge tooLarge = ex instanceof HttpMessageNotReadableException ? cause(ex, BodyLimitFilter.TooLarge.class) : null;
        if (tooLarge != null) {
            status = HttpStatus.PAYLOAD_TOO_LARGE;
            message = tooLarge.getMessage();
        } else if (ex instanceof ResponseStatusException rse && rse.getReason() != null) {
            message = rse.getReason();
        } else if (body instanceof ProblemDetail problem && problem.getDetail() != null) {
            message = problem.getDetail();
        } else {
            message = ex.getMessage() == null ? status.getReasonPhrase() : ex.getMessage();
        }
        HttpHeaders json = new HttpHeaders();
        json.putAll(headers);
        json.setContentType(MediaType.APPLICATION_JSON);
        return super.handleExceptionInternal(ex, ErrorBody.of(status.name(), message), json, status, request);
    }

    private static ResponseEntity<Map<String, Object>> respond(String code, String message, Object details) {
        Map<String, Object> body = ErrorBody.of(code, message);
        if (details != null) {
            body.put("details", details);
        }
        // JSON whatever the request accepts: an error must never turn into a second one (406) on its way out.
        return ResponseEntity.status(statusOf(code)).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private static <T extends Throwable> T cause(Throwable e, Class<T> type) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (type.isInstance(t)) {
                return type.cast(t);
            }
        }
        return null;
    }
}
