package limitium.art.camunda.backend.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class UrlsTest {

    @Test
    @DisplayName("credentials are dropped from a URL, and from a message quoting one; anything else is left as it is")
    void withoutCredentials() {
        assertEquals("https://host/repo.git", Urls.withoutCredentials("https://user:token@host/repo.git"));
        assertEquals("ssh://git.example/rules.git", Urls.withoutCredentials("ssh://git@git.example/rules.git"));
        assertEquals("http://qwen:8000/v1 cannot be reached", Urls.withoutCredentials("http://key:secret@qwen:8000/v1 cannot be reached"));
        assertEquals("fetch from https://host/r.git failed: not authorized",
                Urls.withoutCredentials("fetch from https://u:p@host/r.git failed: not authorized"));
        assertEquals("file:///git/rules.git", Urls.withoutCredentials("file:///git/rules.git"));
        assertEquals("write to alice@example.com", Urls.withoutCredentials("write to alice@example.com"));
        assertNull(Urls.withoutCredentials(null));
    }
}
