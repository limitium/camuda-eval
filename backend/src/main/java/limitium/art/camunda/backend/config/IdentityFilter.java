package limitium.art.camunda.backend.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import limitium.art.camunda.backend.git.UserContext;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;

/**
 * Who is calling, settled once for every API request before any controller runs: the proxy's header,
 * or the configured stand-in where anonymous use is allowed. A request with neither is answered 401
 * here, so no endpoint — a read, a test run, a question to the assistant — is reachable without an
 * identity, and no endpoint has to remember to ask for one. Controllers read it with
 * {@code @RequestAttribute(IdentityFilter.USER)}.
 */
public class IdentityFilter extends OncePerRequestFilter {

    /** The request attribute holding the caller's identity. */
    public static final String USER = "camunda-eval.user";

    private final UserContext users;

    public IdentityFilter(UserContext users) {
        this.users = users;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String user;
        try {
            user = users.require(request);
        } catch (ResponseStatusException e) {
            HttpStatus status = HttpStatus.valueOf(e.getStatusCode().value());
            ErrorBody.write(response, status, status.name(), e.getReason());
            return;
        }
        request.setAttribute(USER, user);
        chain.doFilter(request, response);
    }
}
