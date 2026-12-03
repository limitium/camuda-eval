package limitium.art.camunda.backend.controller;

import limitium.art.camunda.backend.git.WorkspaceResolver;
import limitium.art.camunda.backend.service.VersionedFiles;
import limitium.art.camunda.evaluator.testspec.TestSpec;
import limitium.art.camunda.evaluator.testspec.TestSpecHints;
import limitium.art.camunda.evaluator.testspec.TestSpecValidator;
import limitium.art.camunda.evaluator.testspec.TestSpecWriter;
import org.camunda.bpm.model.dmn.Dmn;
import org.camunda.bpm.model.dmn.DmnModelInstance;
import org.camunda.bpm.model.dmn.instance.Decision;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A space's tables (DMN files): listed, read with their version, created, saved over the version the
 * caller saw, and removed. Content is checked as the bytes it arrived as — the XML says its own
 * encoding — never through the platform's default charset.
 */
@RestController
@RequestMapping("/api/dmn")
public class DmnController {

    private static final String SUFFIX = ".dmn";

    /** The flat directories, used only when the git layer is off. */
    private final Path dmnDir;
    private final Path yamlDir;
    private final WorkspaceResolver workspaces;
    private final VersionedFiles files;

    public DmnController(@Qualifier("dmnDir") Path dmnDir, @Qualifier("yamlDir") Path yamlDir,
                         WorkspaceResolver workspaces, VersionedFiles files) {
        this.dmnDir = dmnDir;
        this.yamlDir = yamlDir;
        this.workspaces = workspaces;
        this.files = files;
    }

    private Path dmn(String ws) {
        return workspaces.dmnDir(ws, dmnDir);
    }

    private Path yaml(String ws) {
        return workspaces.yamlDir(ws, yamlDir);
    }

    @GetMapping
    public List<Map<String, Object>> listDmnFiles(@RequestParam(value = "ws", required = false) String ws) throws IOException {
        Path dir = dmn(ws);
        if (Files.notExists(dir)) {
            return Collections.emptyList();
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(p -> p.toString().endsWith(SUFFIX))
                    .map(DmnController::fileInfo)
                    .collect(Collectors.toList());
        }
    }

    /** Returns the content with its ETag, which a later save must present as If-Match. */
    @GetMapping("/{name}")
    public ResponseEntity<byte[]> getDmnFile(@PathVariable String name,
                                             @RequestParam(value = "ws", required = false) String ws) throws IOException {
        Path file = workspaces.file(dmn(ws), name);
        if (Files.notExists(file)) {
            return ResponseEntity.notFound().build();
        }
        byte[] content = Files.readAllBytes(file);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/xml"))
                .eTag(VersionedFiles.etag(content))
                .body(content);
    }

    @PostMapping
    public Map<String, Object> uploadDmnFile(@RequestParam("file") MultipartFile file,
                                             @RequestParam(value = "name", required = false) String name,
                                             @RequestParam(value = "ws", required = false) String ws) throws IOException {
        if (file.isEmpty()) {
            throw ApiException.badRequest("file is required");
        }
        String fileName = name != null ? name : file.getOriginalFilename();
        if (fileName == null || fileName.isBlank()) {
            throw ApiException.badRequest("name the file");
        }
        if (!fileName.endsWith(SUFFIX)) {
            fileName = fileName + SUFFIX;
        }

        byte[] bytes = file.getBytes();
        String problem = problemWith(bytes);
        if (problem != null) {
            throw ApiException.badRequest("Invalid DMN file: " + problem);
        }

        Path dst = workspaces.file(dmn(ws), fileName);
        if (workspaces.requirePrecondition()) {
            // Upload creates. Replacing an existing file this way would skip the precondition every
            // other write carries, so where editing is shared it is refused and the caller edits
            // instead. Created atomically: of two uploads racing, exactly one wins.
            if (!files.create(dst, bytes)) {
                throw ApiException.conflict(fileName + " already exists in this working space; edit it rather than upload over it");
            }
        } else {
            VersionedFiles.writeAtomically(dst, bytes);
        }

        // The paired test spec, generated from the table, unless one is already there.
        String base = fileName.substring(0, fileName.length() - SUFFIX.length());
        Path yamlFile = workspaces.file(yaml(ws), base + ".yaml");
        files.create(yamlFile, testSpecSkeleton(new String(bytes, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));

        return fileInfo(dst);
    }

    @PutMapping("/{name}")
    public ResponseEntity<Map<String, Object>> updateDmnFile(
            @PathVariable String name,
            @RequestParam(value = "ws", required = false) String ws,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody byte[] content) throws IOException {
        if (!name.endsWith(SUFFIX)) {
            throw ApiException.badRequest("a table is saved as a " + SUFFIX + " file, not " + name);
        }
        String problem = problemWith(content);
        if (problem != null) {
            throw ApiException.badRequest("Invalid DMN content: " + problem);
        }
        Path dst = workspaces.file(dmn(ws), name);
        VersionedFiles.WriteResult result = files.write(dst, content, ifMatch, workspaces.requirePrecondition());
        return ResponseEntity.status(result.status).eTag(result.etag).body(result.body);
    }

    /**
     * Removes a file and its tests, if the caller's {@code If-Match} names the version on disk — removing
     * a version you have not seen discards a colleague's work as surely as overwriting it.
     */
    @DeleteMapping("/{name}")
    public ResponseEntity<?> deleteDmnFile(@PathVariable String name,
                                           @RequestParam(value = "ws", required = false) String ws,
                                           @RequestHeader(value = "If-Match", required = false) String ifMatch) throws IOException {
        Path file = workspaces.file(dmn(ws), name);
        VersionedFiles.WriteResult result = files.delete(file, ifMatch, workspaces.requirePrecondition());
        if (!result.ok()) {
            return ResponseEntity.status(result.status).body(result.body);
        }
        String fileName = file.getFileName().toString();
        if (fileName.endsWith(SUFFIX)) {
            String base = fileName.substring(0, fileName.length() - SUFFIX.length());
            Path yaml = workspaces.file(yaml(ws), base + ".yaml");
            files.delete(yaml, null, false);
        }
        return ResponseEntity.noContent().build();
    }

    /**
     * A starter test spec already shaped for the uploaded file: a block per decision with the
     * variables a test actually supplies, and no rows. Getting the column names right by hand is the
     * tedious part, and for a chained decision it is not even obvious — the names are the upstream
     * inputs, not the ones the decision declares.
     */
    private static String testSpecSkeleton(String dmnContent) {
        try {
            TestSpec skeleton = TestSpecHints.skeleton(dmnContent);
            return skeleton.decisions.isEmpty() ? "tests: []\n" : TestSpecWriter.write(skeleton);
        } catch (RuntimeException e) {
            return "tests: []\n";
        }
    }

    /**
     * Problems in the test spec paired with this DMN. The spec is the table's usage, so a rename in
     * the table leaves it parsing perfectly while testing something that no longer exists; only
     * comparing the two finds it. Errors block a merge or a tag, warnings do not.
     */
    @GetMapping("/{name}/test-problems")
    public ResponseEntity<?> testProblems(@PathVariable String name,
                                          @RequestParam(value = "ws", required = false) String ws) throws IOException {
        Path dmn = workspaces.file(dmn(ws), name);
        if (Files.notExists(dmn)) {
            return ResponseEntity.notFound().build();
        }
        String base = name.endsWith(SUFFIX) ? name.substring(0, name.length() - SUFFIX.length()) : name;
        Path yaml = workspaces.file(yaml(ws), base + ".yaml");
        String spec = Files.exists(yaml) ? Files.readString(yaml) : "tests: []\n";
        List<TestSpecValidator.Problem> problems = TestSpecValidator.validate(Files.readString(dmn), spec);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("problems", problems);
        body.put("hasErrors", TestSpecValidator.hasErrors(problems));
        return ResponseEntity.ok(body);
    }

    /**
     * What the test editor can offer: decisions in this file, the variables each one needs supplied,
     * and the outputs an expectation column may target.
     */
    @GetMapping("/{name}/test-hints")
    public ResponseEntity<?> testHints(@PathVariable String name,
                                       @RequestParam(value = "ws", required = false) String ws) throws IOException {
        Path file = workspaces.file(dmn(ws), name);
        if (Files.notExists(file)) {
            return ResponseEntity.notFound().build();
        }
        List<TestSpecHints.DecisionHint> hints;
        try {
            hints = TestSpecHints.of(Files.readString(file));
        } catch (RuntimeException e) {
            throw ApiException.badRequest("could not read decisions: " + e.getMessage());
        }
        return ResponseEntity.ok(Collections.singletonMap("decisions", hints));
    }

    private static Map<String, Object> fileInfo(Path p) {
        try {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", p.getFileName().toString());
            m.put("size", Files.size(p));
            m.put("modified", Files.getLastModifiedTime(p).toInstant().toString());
            return m;
        } catch (IOException e) {
            return Collections.singletonMap("name", p.getFileName().toString());
        }
    }

    /** Why the bytes are not a table this engine can run (null when they are), parsed as they arrived. */
    static String problemWith(byte[] content) {
        if (content == null || new String(content, StandardCharsets.UTF_8).isBlank()) {
            return "DMN content is empty";
        }
        DmnModelInstance model;
        try {
            model = Dmn.readModelFromStream(new ByteArrayInputStream(content));
        } catch (Exception e) {
            return "XML parsing error: " + e.getMessage();
        }
        if (model == null) {
            return "Failed to parse DMN model - no model instance created";
        }
        if (model.getDefinitions() == null) {
            return "Invalid DMN structure - missing definitions element";
        }
        if (model.getModelElementsByType(Decision.class).isEmpty()) {
            return "DMN model must contain at least one decision";
        }
        return null;
    }
}
