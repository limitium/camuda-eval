package limitium.art.camunda.backend.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/**
 * Cross-site request forgery. A page on another site can make a browser send a form or a plain POST
 * here, with the proxy's sign-in attached — but it cannot add a header of its own without asking this
 * server first (a CORS preflight), which this server never approves. So every change must carry
 * {@code X-Requested-By: camunda-eval}, which only this app's own pages send. Reads are left alone:
 * they change nothing, and another site cannot read the answer.
 */
public class RequestedByFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Requested-By";
    public static final String VALUE = "camunda-eval";

    private static final Set<String> READS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (READS.contains(request.getMethod()) || VALUE.equals(request.getHeader(HEADER))) {
            chain.doFilter(request, response);
            return;
        }
        ErrorBody.write(response, HttpStatus.FORBIDDEN, "CSRF",
                "a change is accepted only from this app's own pages: the " + HEADER + " header is missing");
    }
}
