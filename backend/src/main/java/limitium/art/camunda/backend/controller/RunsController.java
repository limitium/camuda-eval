package limitium.art.camunda.backend.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import limitium.art.camunda.backend.model.TestResult;
import limitium.art.camunda.backend.model.TestStatistics;
import limitium.art.camunda.backend.service.TestExecutionService;
import limitium.art.camunda.backend.service.VersionedFiles;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Test runs of a table's content as it is on screen, saved or not: started here, then polled for
 * their status, which says per case what passed. Each run keeps its own folder under the data root —
 * the content it ran, its log and its status — and only the newest {@code dmn.runs.keep} are kept.
 */
@RestController
@RequestMapping("/api/runs")
public class RunsController {

    private static final Logger log = LoggerFactory.getLogger(RunsController.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** A table's name: it becomes a folder and two file names, so nothing that could leave the runs folder. */
    private static final Pattern FILE_NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");
    private static final Pattern RUN_ID = Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
    private static final String STATUS = "status.json";

    private final ExecutorService executorService;
    private final TestExecutionService testExecutionService;
    /** Under the mounted data root, not /tmp, so a run's status survives a restart. */
    private final Path runsDir;
    private final int keep;
    private final ReentrantLock pruning = new ReentrantLock();

    public RunsController(ExecutorService executorService, TestExecutionService testExecutionService,
                          @Qualifier("runsDir") Path runsDir, @Value("${dmn.runs.keep:200}") int keep) {
        this.executorService = executorService;
        this.testExecutionService = testExecutionService;
        this.runsDir = runsDir.toAbsolutePath().normalize();
        this.keep = Math.max(1, keep);
    }

    @PostMapping
    public Map<String, Object> createRun(@RequestParam("fileName") String fileName,
                                         @RequestParam("dmnContent") MultipartFile dmnContent,
                                         @RequestParam("yamlContent") MultipartFile yamlContent) throws IOException {
        if (fileName == null || !FILE_NAME.matcher(fileName).matches()) {
            throw ApiException.badRequest("fileName must be a table's name: letters, digits, '.', '_' or '-', starting with a letter or digit");
        }
        String runId = UUID.randomUUID().toString();
        Path runDir = runsDir.resolve(fileName).resolve(runId).normalize();
        if (!runDir.startsWith(runsDir) || !runDir.getParent().getParent().equals(runsDir)) {
            throw ApiException.badRequest("fileName must be a table's name");
        }

        String dmnXml = new String(dmnContent.getBytes(), StandardCharsets.UTF_8);
        String yamlText = new String(yamlContent.getBytes(), StandardCharsets.UTF_8);
        Files.createDirectories(runDir);
        Files.writeString(runDir.resolve(fileName + ".dmn"), dmnXml);
        Files.writeString(runDir.resolve(fileName + ".yaml"), yamlText);
        Path statusFile = runDir.resolve(STATUS);
        Path logFile = runDir.resolve("log.txt");
        Files.writeString(logFile, "Test execution starting...\n");

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("id", runId);
        status.put("fileName", fileName);
        status.put("startedAt", Instant.now().toString());
        status.put("state", "running");
        // Content hashes let a release prove that a passing run matches the content being tagged.
        status.put("dmnSha256", sha256(dmnXml));
        status.put("yamlSha256", sha256(yamlText));
        // Written before the run is handed over, so a poll finds it from the first moment; the run
        // itself writes every later state, so this write never lands after its result.
        writeJson(statusFile, status);
        Map<String, Object> started = new LinkedHashMap<>(status);

        try {
            executorService.submit(() -> run(status, dmnXml, yamlText, statusFile, logFile));
        } catch (RejectedExecutionException e) {
            // Never left "running": the run will not happen, and its status says so.
            status.put("state", "failed");
            status.put("result", "failed");
            status.put("error", "too many test runs are waiting");
            status.put("coverage", emptyCoverage());
            writeJson(statusFile, status);
            throw new ApiException("BUSY", "too many test runs are waiting; try again in a moment");
        }
        prune();
        return started;
    }

    @GetMapping("/{id}/status")
    public ResponseEntity<byte[]> getRunStatus(@PathVariable String id) throws IOException {
        Path status = RUN_ID.matcher(id).matches() ? findRunFile(id) : null;
        if (status == null) {
            throw new ApiException("NO_SUCH_RUN", "there is no test run " + id);
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(Files.readAllBytes(status));
    }

    // --- the run ----------------------------------------------------------------------------

    private void run(Map<String, Object> status, String dmnXml, String yamlText, Path statusFile, Path logFile) {
        Consumer<String> progress = line -> appendLine(logFile, line);
        try {
            progress.accept("Loading DMN and YAML files...");
            TestStatistics stats = testExecutionService.runYamlTests(dmnXml, yamlText, progress);

            StringBuilder summary = new StringBuilder("\nTest execution completed.\nResults:\n");
            for (TestResult result : stats.results) {
                summary.append(result.passed ? "OK: " : "FAIL: ").append(result.testName);
                if (!result.passed) {
                    summary.append(" -> ").append(result.errorMessage);
                }
                summary.append('\n');
            }
            Files.writeString(logFile, summary.toString(), StandardOpenOption.APPEND);

            status.put("state", "finished");
            status.put("finishedAt", Instant.now().toString());
            status.put("result", stats.failedTests > 0 ? "failed" : "passed");
            status.put("coverage", coverageSummary(stats));
            // Structured per case, so the editor can mark the failing row rather than asking someone
            // to read a log.
            List<Map<String, Object>> cases = new ArrayList<>();
            for (TestResult result : stats.results) {
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("name", result.testName);
                one.put("passed", result.passed);
                one.put("error", result.passed ? null : result.errorMessage);
                cases.add(one);
            }
            status.put("tests", cases);
        } catch (Exception e) {
            String detailed = TestExecutionService.formatExceptionWithCauses(e);
            appendLine(logFile, "Test execution failed: " + detailed);
            status.put("state", "failed");
            status.put("error", detailed);
            status.put("result", "failed");
            status.put("coverage", emptyCoverage());
        } finally {
            try {
                writeJson(statusFile, status);
            } catch (UncheckedIOException e) {
                log.warn("the status of test run {} could not be written: {}", status.get("id"), e.getMessage());
            }
        }
    }

    // --- keeping the newest runs ------------------------------------------------------------

    /**
     * Keeps the newest {@code keep} runs and removes the rest, oldest first. A run still running is
     * never removed while it is young: a burst of queued runs must not lose its own folders.
     */
    void prune() {
        if (!pruning.tryLock()) {
            return; // another request is pruning right now
        }
        try {
            List<Path> runs = new ArrayList<>();
            try (Stream<Path> tables = Files.list(runsDir)) {
                for (Path table : (Iterable<Path>) tables::iterator) {
                    if (Files.isDirectory(table)) {
                        try (Stream<Path> each = Files.list(table)) {
                            each.filter(Files::isDirectory).forEach(runs::add);
                        }
                    }
                }
            }
            if (runs.size() <= keep) {
                return;
            }
            runs.sort(Comparator.comparing(RunsController::modified).reversed());
            Instant stale = Instant.now().minusSeconds(24 * 3600);
            for (Path run : runs.subList(keep, runs.size())) {
                if (!running(run) || modified(run).toInstant().isBefore(stale)) {
                    deleteTree(run);
                }
            }
        } catch (IOException e) {
            log.warn("old test runs could not be removed: {}", e.getMessage());
        } finally {
            pruning.unlock();
        }
    }

    private static FileTime modified(Path run) {
        try {
            return Files.getLastModifiedTime(run.resolve(STATUS));
        } catch (IOException e) {
            try {
                return Files.getLastModifiedTime(run);
            } catch (IOException gone) {
                return FileTime.fromMillis(0);
            }
        }
    }

    private static void deleteTree(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static boolean running(Path run) {
        try {
            return "running".equals(JSON.readTree(run.resolve(STATUS).toFile()).path("state").asText());
        } catch (IOException e) {
            return false;
        }
    }

    // --- lookup -----------------------------------------------------------------------------

    /** Run ids are unique, but they live under a per-table folder, so a lookup scans one level. */
    private Path findRunFile(String runId) throws IOException {
        if (Files.notExists(runsDir)) {
            return null;
        }
        try (Stream<Path> tables = Files.list(runsDir)) {
            return tables.filter(Files::isDirectory)
                    .map(table -> table.resolve(runId).resolve(STATUS))
                    .filter(Files::isRegularFile)
                    .findFirst()
                    .orElse(null);
        }
    }

    // --- output -----------------------------------------------------------------------------

    private static Map<String, Object> coverageSummary(TestStatistics stats) {
        Map<String, Object> coverage = new LinkedHashMap<>();
        coverage.put("totalTests", stats.totalTests);
        coverage.put("passedTests", stats.passedTests);
        coverage.put("failedTests", stats.failedTests);
        coverage.put("testCoveragePercent", stats.coveragePercent);
        coverage.put("dmnTotalRules", stats.coverageStats.totalRules);
        coverage.put("dmnCoveredRules", stats.coverageStats.coveredRules);
        coverage.put("dmnCoveragePercent", Math.round(stats.coverageStats.coveragePercent * 100));
        return coverage;
    }

    private static Map<String, Object> emptyCoverage() {
        Map<String, Object> coverage = new LinkedHashMap<>();
        coverage.put("totalTests", 0);
        coverage.put("passedTests", 0);
        coverage.put("failedTests", 1);
        coverage.put("testCoveragePercent", 0);
        coverage.put("dmnTotalRules", 0);
        coverage.put("dmnCoveredRules", 0);
        coverage.put("dmnCoveragePercent", 0);
        return coverage;
    }

    // --- io helpers -------------------------------------------------------------------------

    /** Appends one line; progress logging must never break the run. */
    private static void appendLine(Path logFile, String line) {
        try {
            Files.writeString(logFile, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // the run goes on without its log line
        }
    }

    /** Polled while the run writes it: swapped in whole, so a poll never reads half a status. */
    private static void writeJson(Path file, Map<String, Object> data) {
        try {
            VersionedFiles.writeAtomically(file, JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(new LinkedHashMap<>(data)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String sha256(String content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
