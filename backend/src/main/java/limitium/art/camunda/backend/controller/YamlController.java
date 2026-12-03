package limitium.art.camunda.backend.controller;

import limitium.art.camunda.backend.git.WorkspaceResolver;
import limitium.art.camunda.backend.service.VersionedFiles;
import limitium.art.camunda.evaluator.testspec.TestSpecReader;
import limitium.art.camunda.evaluator.testspec.TestSpecWriter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** A table's test spec: read with its version, and saved over the version the caller saw. */
@RestController
@RequestMapping("/api/yaml")
public class YamlController {

    /** The flat directories, used only when the git layer is off. */
    private final Path yamlDir;
    private final Path dmnDir;
    private final WorkspaceResolver workspaces;
    private final VersionedFiles files;

    public YamlController(@Qualifier("yamlDir") Path yamlDir, @Qualifier("dmnDir") Path dmnDir,
                          WorkspaceResolver workspaces, VersionedFiles files) {
        this.yamlDir = yamlDir;
        this.dmnDir = dmnDir;
        this.workspaces = workspaces;
        this.files = files;
    }

    private Path yaml(String ws) {
        return workspaces.yamlDir(ws, yamlDir);
    }

    private Path dmn(String ws) {
        return workspaces.dmnDir(ws, dmnDir);
    }

    /** Returns the content with its ETag, which a later save must present as If-Match. */
    @GetMapping("/{name}")
    public ResponseEntity<byte[]> getYamlFile(@PathVariable String name,
                                              @RequestParam(value = "ws", required = false) String ws) throws IOException {
        Path file = workspaces.file(yaml(ws), name);
        if (Files.notExists(file)) {
            return ResponseEntity.notFound().build();
        }
        byte[] content = Files.readAllBytes(file);
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_PLAIN)
                .eTag(VersionedFiles.etag(content))
                .body(content);
    }

    /**
     * Saves the test spec in canonical form when it parses, and as written when it does not.
     *
     * <p>Canonical on every save keeps git diffs free of formatting churn, so two editors that disagree
     * about quoting cannot manufacture a conflict, and a reformat-only save leaves the ETag unchanged.
     * A spec that does not parse is saved as typed: its author is mid-edit, and errors are reported
     * inline rather than by refusing the save.
     *
     * <p>The response carries what was actually stored, so the editor can show that rather than drift
     * from it.
     */
    @PutMapping("/{name}")
    public ResponseEntity<Map<String, Object>> updateYamlFile(
            @PathVariable String name,
            @RequestParam(value = "ws", required = false) String ws,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody String content) throws IOException {

        Path dst = workspaces.file(yaml(ws), name);
        if (!dst.toString().endsWith(".yaml")) {
            throw ApiException.badRequest("Only .yaml supported");
        }

        String fileName = dst.getFileName().toString();
        String base = fileName.substring(0, fileName.length() - 5);
        Path dmn = workspaces.file(dmn(ws), base + ".dmn");
        if (Files.notExists(dmn)) {
            throw ApiException.notFound("Paired DMN not found: " + dmn.getFileName());
        }
        if (Files.notExists(dst)) {
            throw ApiException.notFound("YAML not initialized. Create DMN first.");
        }
        if (content == null || content.isEmpty()) {
            throw ApiException.badRequest("Body required");
        }

        String stored = canonical(content);
        VersionedFiles.WriteResult result = files.write(
                dst, stored.getBytes(StandardCharsets.UTF_8), ifMatch, workspaces.requirePrecondition());
        Map<String, Object> body = new LinkedHashMap<>(result.body);
        if (result.ok()) {
            body.put("content", stored);
            body.put("canonicalized", !stored.equals(content));
        }
        return ResponseEntity.status(result.status).eTag(result.etag).body(body);
    }

    private static String canonical(String content) {
        try {
            return TestSpecWriter.write(TestSpecReader.read(content));
        } catch (RuntimeException e) {
            return content;
        }
    }
}
