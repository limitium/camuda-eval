package limitium.art.camunda.backend.git;

import limitium.art.camunda.backend.config.GitProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A space id comes from a URL and names a ref and a folder: anything but a strict slug is not one. */
class WorkspaceIdTest {

    @Test
    @DisplayName("a name that walks out of its part is not a space id: no '/', '..', '__' or odd characters")
    void traversalIsNotAnId() {
        assertNull(WorkspaceId.parse("feature/alice/foo/../main"));
        assertNull(WorkspaceId.parse("feature/alice/../../../etc"));
        assertNull(WorkspaceId.parse("feature/../x"));
        assertNull(WorkspaceId.parse("feature/alice/.."));
        assertNull(WorkspaceId.parse("feature/alice/."));
        assertNull(WorkspaceId.parse("feature/alice/a..b"));
        assertNull(WorkspaceId.parse("feature/a__b/c"));
        assertNull(WorkspaceId.parse("feature/Alice/x"));
        assertNull(WorkspaceId.parse("feature/alice/x y"));
        assertNull(WorkspaceId.parse("feature/alice/-x"));
        assertNull(WorkspaceId.parse("feature/alice/x.lock"));
        assertNull(WorkspaceId.parse("feature/alice/"));
        assertNotNull(WorkspaceId.parse("feature/alice/pricing-q4.v2_final"));
    }

    @Test
    @DisplayName("two ids never share a checkout folder")
    void foldersNeverCollide() {
        WorkspaceId a = WorkspaceId.of(WorkspaceId.Kind.FEATURE, "a__b", "c");
        WorkspaceId b = WorkspaceId.of(WorkspaceId.Kind.FEATURE, "a", "b__c");
        assertEquals("a_b", a.owner);
        assertEquals("b_c", b.name);
        assertNotEquals(a.checkoutDir(), b.checkoutDir());
        assertEquals("feature__alice__pricing-q4", WorkspaceId.parse("feature/alice/pricing-q4").checkoutDir(),
                "existing folder names stay as they were");
        assertEquals("x-lock", WorkspaceId.of(WorkspaceId.Kind.FEATURE, "alice", "x.lock").name);
        assertEquals("a.b", WorkspaceId.of(WorkspaceId.Kind.FEATURE, "alice", "a...b").name);
        assertThrows(IllegalArgumentException.class, () -> WorkspaceId.of(WorkspaceId.Kind.FEATURE, "../..", "x"));
    }

    @Test
    @DisplayName("a request naming an invalid space is refused before anything is locked or read: 400, else 404")
    void requestsAreRefused() throws Exception {
        GitProperties p = new GitProperties();
        p.setEnabled(true);
        GitRuleStore store = new GitRuleStore(p, Path.of("build/tmp/workspace-id-test", String.valueOf(System.nanoTime())));
        WorkspaceResolver resolver = new WorkspaceResolver(p, store);
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> resolver.dmnDir("feature/alice/foo/../main", null)).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
                () -> resolver.dmnDir("main", null)).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
                () -> resolver.dmnDir("feature/alice/nothing-here", null)).getStatusCode());

        SpaceEditInterceptor interceptor = new SpaceEditInterceptor(p, store);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setParameter("ws", "feature/alice/foo/../main");
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> interceptor.preHandle(request, new MockHttpServletResponse(), null)).getStatusCode());
        request.setParameter("ws", "feature/alice/gone");
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
                () -> interceptor.preHandle(request, new MockHttpServletResponse(), null)).getStatusCode());
        assertEquals(0, store.spaceLock(WorkspaceId.parse("feature/alice/gone")).getReadLockCount(), "released when refused");
    }
}
