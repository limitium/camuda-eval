package limitium.art.camunda.backend.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.util.StreamUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.util.HtmlUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The interface's one page, told where it is served from. Behind a path prefix ({@code BASE_URL}) the
 * page gets a {@code <base href>} — so its relative asset URLs resolve under the prefix on any route —
 * and {@code window.BASE_URL}, which the API client puts in front of every call. Every other route of
 * the interface is served the same page (see {@code WebConfig#interfacePages}).
 */
@Controller
public class IndexController {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern HEAD = Pattern.compile("(?i)<head(\\s[^>]*)?>");

    private final String basePath;
    /** The built index does not change while the server runs: read once. */
    private volatile Optional<String> page;

    public IndexController(@Value("${BASE_URL:}") String baseUrl) {
        String trimmed = baseUrl == null ? "" : baseUrl.trim().replaceAll("^/+|/+$", "");
        this.basePath = trimmed.isEmpty() ? "" : "/" + trimmed;
    }

    @GetMapping({"/", "/index.html"})
    public ResponseEntity<String> index() {
        return html()
                .map(html -> ResponseEntity.ok().contentType(MediaType.TEXT_HTML).cacheControl(CacheControl.noCache()).body(html))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /** The page with its location filled in; empty when this server was built without the interface. */
    public Optional<String> html() {
        Optional<String> html = page;
        if (html == null) {
            html = render();
            page = html;
        }
        return html;
    }

    private Optional<String> render() {
        Resource resource = new ClassPathResource("static/index.html");
        if (!resource.exists()) {
            return Optional.empty();
        }
        try {
            String html = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
            return Optional.of(withLocation(html, basePath));
        } catch (IOException e) {
            throw new UncheckedIOException("the interface's index cannot be read", e);
        }
    }

    /**
     * The base tag first in the head, before anything with a URL. The path is escaped for where it goes:
     * HTML-escaped in the attribute, and JSON-encoded in the script with {@code <} escaped too, so no
     * value can end the script element early.
     */
    static String withLocation(String html, String basePath) {
        String script;
        try {
            script = JSON.writeValueAsString(basePath).replace("<", "\\u003c");
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        String injected = "\n    <base href=\"" + HtmlUtils.htmlEscape(basePath + "/") + "\">"
                + "\n    <script>window.BASE_URL = " + script + ";</script>";
        Matcher head = HEAD.matcher(html);
        return head.find()
                ? html.substring(0, head.end()) + injected + html.substring(head.end())
                : injected + html;
    }
}
