package limitium.art.camunda.backend.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The index is told where it is served from, in a way no path can break out of. */
class IndexControllerTest {

    private static final String PAGE = "<!doctype html><html><head lang=\"en\"><link href=\"./assets/a.css\"></head><body></body></html>";

    @Test
    @DisplayName("behind a prefix: a base href ending in a slash, and the prefix for the API client")
    void prefix() {
        String html = IndexController.withLocation(PAGE, "/myapp");
        assertTrue(html.contains("<base href=\"/myapp/\">"), html);
        assertTrue(html.contains("<script>window.BASE_URL = \"/myapp\";</script>"), html);
        assertTrue(html.indexOf("<base") < html.indexOf("./assets/a.css"), "first in the head, before any URL");
        assertEquals(PAGE.length(), html.replaceAll("\\n\\s*<base[^>]*>\\n\\s*<script>[^<]*</script>", "").length());
    }

    @Test
    @DisplayName("served at the root: base href is the root, BASE_URL is empty")
    void root() {
        String html = IndexController.withLocation(PAGE, "");
        assertTrue(html.contains("<base href=\"/\">"), html);
        assertTrue(html.contains("window.BASE_URL = \"\";"), html);
    }

    @Test
    @DisplayName("a quote or a closing tag in the path cannot end the attribute or the script")
    void escaped() {
        String html = IndexController.withLocation(PAGE, "/a\"b</script><script>alert(1)");
        assertFalse(html.contains("</script><script>alert(1)"), html);
        assertTrue(html.contains("window.BASE_URL = \"/a\\\"b\\u003c/script>\\u003cscript>alert(1)\";"), html);
        assertTrue(html.contains("<base href=\"/a&quot;b&lt;/script&gt;&lt;script&gt;alert(1)/\">"), html);
    }
}
