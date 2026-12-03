package limitium.art.camunda.backend.controller;

import limitium.art.camunda.backend.config.BodyLimitFilter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** One error shape, and one status per refusal code wherever it is raised. */
class ApiErrorsTest {

    @Test
    @DisplayName("each refusal code has its status: wrong request 400, not allowed 403, not there 404, a server down 503, else 409")
    void statusPerCode() {
        assertEquals(HttpStatus.BAD_REQUEST, ApiErrors.statusOf("NOT_A_VERSION"));
        assertEquals(HttpStatus.BAD_REQUEST, ApiErrors.statusOf("BAD_REQUEST"));
        assertEquals(HttpStatus.FORBIDDEN, ApiErrors.statusOf("DRAFT_PUBLISH_DISABLED"));
        assertEquals(HttpStatus.FORBIDDEN, ApiErrors.statusOf("DEPLOY_ONLY"));
        assertEquals(HttpStatus.FORBIDDEN, ApiErrors.statusOf("NOT_OWNER"));
        for (String code : new String[]{"NO_SUCH_APPLICATION", "NO_SUCH_VERSION", "NO_SUCH_SPACE", "NO_SUCH_COMMIT", "NO_GIT", "NOT_FOUND"}) {
            assertEquals(HttpStatus.NOT_FOUND, ApiErrors.statusOf(code), code);
        }
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ApiErrors.statusOf("UNREACHABLE"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ApiErrors.statusOf("REMOTE_UNREACHABLE"));
        for (String code : new String[]{"TESTS_FAILED", "NOT_EXCLUSIVE", "MOVED", "BEHIND", "PLAN_CHANGED", "TOPIC_NOT_READY", "EXCLUSIVITY_UNKNOWN"}) {
            assertEquals(HttpStatus.CONFLICT, ApiErrors.statusOf(code), code);
        }
    }

    @Test
    @DisplayName("a refusal keeps its extra fields beside code and error")
    void extraFields() {
        ResponseEntity<Map<String, Object>> r = new ApiErrors().refused(new ApiException("NOT_OWNER", "not yours").with("owner", "alice"));
        assertEquals(403, r.getStatusCode().value());
        assertEquals(Map.of("code", "NOT_OWNER", "error", "not yours", "owner", "alice"), r.getBody());
    }

    @Test
    @DisplayName("a ResponseStatusException says its reason under error, not Spring's status phrase")
    void responseStatusException() {
        ResponseEntity<Object> r = handle(new ResponseStatusException(HttpStatus.NOT_FOUND, "no such working set: feature/a/b"));
        assertEquals(404, r.getStatusCode().value());
        assertEquals(Map.of("code", "NOT_FOUND", "error", "no such working set: feature/a/b"), r.getBody());
    }

    @Test
    @DisplayName("a body that passed the cap while being read is 413")
    void tooLargeWhileReading() {
        ResponseEntity<Object> r = handle(new HttpMessageNotReadableException("I/O error while reading input message",
                new BodyLimitFilter.TooLarge(5 * 1024 * 1024), null));
        assertEquals(413, r.getStatusCode().value());
        assertEquals(Map.of("code", "PAYLOAD_TOO_LARGE", "error", "the request is larger than the 5 MB this server accepts"), r.getBody());
    }

    private static ResponseEntity<Object> handle(Exception e) {
        try {
            return new ApiErrors().handleException(e, new ServletWebRequest(new MockHttpServletRequest(), new MockHttpServletResponse()));
        } catch (Exception unexpected) {
            throw new AssertionError(unexpected);
        }
    }
}
