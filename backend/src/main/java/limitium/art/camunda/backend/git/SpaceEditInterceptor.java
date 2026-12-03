package limitium.art.camunda.backend.git;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import limitium.art.camunda.backend.config.GitProperties;
import org.eclipse.jgit.lib.Constants;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.file.Files;
import java.util.concurrent.locks.Lock;

/**
 * Holds a space shared for the whole of any request that reads or writes its files, so a save can
 * never interleave with that space's commit, deletion, tidy-up or restore — those take it exclusively.
 * Many saves in one space still run at once; the per-file lock in VersionedFiles orders saves of the
 * same file. A space that no longer exists is an honest 404, checked after the lock is held; a name
 * that is not a valid space id is refused (400) before anything is locked.
 */
@Component
public class SpaceEditInterceptor implements HandlerInterceptor {

    private static final String HELD = SpaceEditInterceptor.class.getName() + ".held";

    private final GitProperties properties;
    private final GitRuleStore store;

    public SpaceEditInterceptor(GitProperties properties, GitRuleStore store) {
        this.properties = properties;
        this.store = store;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        String ws = request.getParameter("ws");
        if (!properties.isEnabled() || ws == null || ws.isBlank()) {
            return true; // flat mode, or the controller reports the missing ws itself
        }
        // A name that is not a valid id is refused before anything is locked or looked up: it comes
        // straight from the URL, and the lock and the folder are both keyed by it.
        WorkspaceId id = WorkspaceResolver.parseOrRefuse(ws);
        Lock lock = store.spaceLock(id).readLock();
        lock.lock();
        if (!Files.exists(store.checkoutOf(id).resolve(Constants.DOT_GIT))) {
            lock.unlock();
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such working set: " + id.branch());
        }
        request.setAttribute(HELD, lock);
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        Object held = request.getAttribute(HELD);
        if (held instanceof Lock) {
            request.removeAttribute(HELD);
            ((Lock) held).unlock();
        }
    }
}
