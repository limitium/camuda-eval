package limitium.art.camunda.backend.controller;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A request this API refuses, said with a code and in words; {@link ApiErrors} gives it its status
 * and the one error shape. Extra fields go into the body beside {@code code} and {@code error}.
 */
public class ApiException extends RuntimeException {

    public final String code;
    public final Map<String, Object> extra = new LinkedHashMap<>();

    public ApiException(String code, String message) {
        super(message);
        this.code = code;
    }

    public ApiException with(String field, Object value) {
        extra.put(field, value);
        return this;
    }

    public static ApiException badRequest(String message) {
        return new ApiException("BAD_REQUEST", message);
    }

    public static ApiException notFound(String message) {
        return new ApiException("NOT_FOUND", message);
    }

    public static ApiException conflict(String message) {
        return new ApiException("CONFLICT", message);
    }

    public static ApiException forbidden(String message) {
        return new ApiException("FORBIDDEN", message);
    }

    /** The git layer is off: there is no history, no space, no version to name. */
    public static ApiException noGit() {
        return new ApiException("NO_GIT", "this instance keeps no git history");
    }

    /** A deploy-only instance makes no branches, tags, spaces or clean-ups. */
    public static ApiException deployOnly(String message) {
        return new ApiException("DEPLOY_ONLY", message);
    }
}
