package limitium.art.camunda.backend.controller;

import limitium.art.camunda.backend.config.GitProperties;
import limitium.art.camunda.backend.git.ElementHistory;
import limitium.art.camunda.backend.git.WorkspaceResolver;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Path;

/**
 * The history of a domain, a table, a rule, a column or one cell — whichever is named — read back
 * from a work space (what it saved but did not commit, then its commits) or from any commit.
 *
 * <pre>
 * GET /api/history?domain=fee&amp;ws=feature/alice/x                                   the domain
 * GET /api/history?domain=fee&amp;rev=v1.1.0&amp;decision=FeeCode                          a table
 * GET /api/history?domain=fee&amp;ws=…&amp;decision=FeeCode&amp;rule=Rule_2                   a rule
 * GET /api/history?domain=fee&amp;ws=…&amp;decision=FeeCode&amp;column=Output_1               a column
 * GET /api/history?domain=fee&amp;ws=…&amp;decision=FeeCode&amp;rule=Rule_2&amp;column=Output_1   one cell
 * </pre>
 *
 * <p>Read only, so a deploy-only instance answers it too.
 */
@RestController
@RequestMapping("/api/history")
public class HistoryController {

    private final ElementHistory history;
    private final WorkspaceResolver workspaces;
    private final GitProperties git;

    public HistoryController(ElementHistory history, WorkspaceResolver workspaces, GitProperties git) {
        this.history = history;
        this.workspaces = workspaces;
        this.git = git;
    }

    @GetMapping
    public ElementHistory.Result history(@RequestParam String domain,
                                         @RequestParam(required = false) String ws,
                                         @RequestParam(required = false) String rev,
                                         @RequestParam(required = false) String decision,
                                         @RequestParam(required = false) String rule,
                                         @RequestParam(required = false) String column) throws IOException {
        if (!git.isEnabled()) {
            throw ApiException.noGit();
        }
        // The domain names a file: the same check as every file read, so it cannot name one elsewhere.
        workspaces.file(Path.of("dmn"), domain + ".dmn");
        if ((ws == null) == (rev == null)) {
            throw ApiException.badRequest("name either a work space (ws) or a commit (rev)");
        }
        if ((rule != null || column != null) && (decision == null || decision.isBlank())) {
            throw ApiException.badRequest("a rule or a column is named inside a table: decision is required");
        }
        ElementHistory.Subject subject = new ElementHistory.Subject(domain, decision, rule, column);
        if (ws != null) {
            workspaces.dmnDir(ws, null); // 404 unless the space has a checkout here
            return history.ofSpace(workspaces.parse(ws), subject);
        }
        ElementHistory.Result result = history.at(rev, subject);
        if (result == null) {
            throw new ApiException("NO_SUCH_COMMIT", "there is no commit " + rev);
        }
        return result;
    }
}
