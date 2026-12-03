package limitium.art.camunda.evaluator.junit;

import limitium.art.camunda.evaluator.DmnEvaluator;
import limitium.art.camunda.evaluator.testspec.CaseRunner;
import limitium.art.camunda.evaluator.testspec.DecisionTests;
import limitium.art.camunda.evaluator.testspec.TestCase;
import limitium.art.camunda.evaluator.testspec.TestSpec;
import limitium.art.camunda.evaluator.testspec.TestSpecReader;
import limitium.art.camunda.evaluator.testspec.TestSpecValidator;
import org.junit.jupiter.api.DynamicTest;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Turns a directory of DMN files and their YAML test specs into JUnit 5 dynamic tests.
 *
 * <p>Cases run through the same {@link CaseRunner} as the editor and the release gate, so a case
 * passes here exactly when it passes there: chains are cut where a block supplies what a table on
 * the way gives, a block may expect results of the tables on the way, {@code ~} expects that no rule
 * matched, and several matched rules are expected as a list.
 *
 * <h2>Directory layout</h2>
 * Every {@code my-decision.dmn} is paired with {@code my-decision.yaml} of the same base name, in the
 * same directory or under a parallel YAML root. A DMN file without one is skipped. The spec is a table
 * per decision: a {@code scenario} column, the values supplied, and {@code =>} columns for the results
 * expected:
 * <pre>{@code
 * tests:
 *   - decision: GenreDecision
 *     columns: [scenario,              preferredGenre, "=> genreRecommendation"]
 *     rows:
 *       - [comedy maps to Comedy,      comedy,         Comedy]
 *       - [anything else is Drama,     "any string",   Drama]
 *   - decision: MovieDecision
 *     columns: [scenario,              preferredGenre, userAge, "=> movieRecommendation"]
 *     rows:
 *       - [action for an adult,        action,         21,      "Action Thriller"]
 * }</pre>
 * A spec that does not match its DMN file (a column no table checks, an unknown decision…) is one
 * failing test saying why, rather than cases failing for reasons they do not show.
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * @TestFactory
 * Stream<DynamicTest> dmnTests() throws Exception {
 *     return DmnYamlTestFactory.from(Paths.get("src/test/resources/dmn"),
 *                                    Paths.get("src/test/resources/yaml"));
 * }
 * }</pre>
 * If both live under the same root, {@link #from(Path)} takes it once.
 *
 * <h2>Coverage</h2>
 * After a file's cases comes one more test, "rule coverage", which logs (java.util.logging, INFO) for
 * every decision table of the file its rules, how many the cases reached and which they did not. It
 * reports and never fails.
 */
public final class DmnYamlTestFactory {

    /**
     * System property naming the root for both DMN and YAML files, used when the given DMN root does
     * not exist. Useful for CI pipelines (e.g. {@code -Ddmn.test.root=./resources}).
     */
    public static final String ROOT_PROPERTY = "dmn.test.root";

    private static final Logger LOG = Logger.getLogger(DmnYamlTestFactory.class.getName());

    private DmnYamlTestFactory() {
    }

    /** Dynamic tests for DMN and YAML files under the same root. */
    public static Stream<DynamicTest> from(Path root) throws Exception {
        return from(root, root);
    }

    /** Dynamic tests for DMN files under one root and their YAML specs under another. */
    public static Stream<DynamicTest> from(Path dmnRoot, Path yamlRoot) throws Exception {
        Objects.requireNonNull(dmnRoot, "dmnRoot must not be null");
        Objects.requireNonNull(yamlRoot, "yamlRoot must not be null");

        if (Files.notExists(dmnRoot)) {
            Path fallback = Paths.get(System.getProperty(ROOT_PROPERTY, "src/test/resources"));
            if (Files.exists(fallback)) {
                dmnRoot = fallback;
                yamlRoot = fallback;
            }
        }
        if (Files.notExists(dmnRoot) || Files.notExists(yamlRoot)) {
            // No resources: JUnit reports the factory as having no tests.
            return Stream.empty();
        }

        List<Path> dmnFiles;
        try (Stream<Path> walk = Files.walk(dmnRoot)) {
            dmnFiles = walk.filter(p -> p.toString().endsWith(".dmn")).sorted().collect(Collectors.toList());
        }
        DmnEvaluator evaluator = new DmnEvaluator();
        List<DynamicTest> tests = new ArrayList<>();
        for (Path dmnFile : dmnFiles) {
            String baseName = stripExtension(dmnFile.getFileName().toString());
            Path yamlFile = yamlRoot.resolve(baseName + ".yaml");
            if (Files.exists(yamlFile)) {
                tests.addAll(testsOf(evaluator, baseName, read(dmnFile), read(yamlFile)));
            }
        }
        return tests.stream();
    }

    /** A file's cases and its coverage report; or, when the spec cannot run, one test saying why. */
    private static List<DynamicTest> testsOf(DmnEvaluator evaluator, String baseName, String dmnXml, String yaml) {
        List<TestSpecValidator.Problem> problems = TestSpecValidator.validate(dmnXml, yaml);
        if (TestSpecValidator.hasErrors(problems)) {
            return failing(baseName + ": the test cases do not match the tables", TestSpecValidator.errorSummary(problems));
        }
        CaseRunner runner;
        try {
            runner = new CaseRunner(evaluator, dmnXml);
        } catch (RuntimeException e) {
            return failing(baseName + ": the DMN cannot be run", e.getMessage());
        }
        TestSpec spec = TestSpecReader.read(yaml);
        List<DynamicTest> tests = new ArrayList<>();
        for (DecisionTests block : spec.decisions) {
            for (TestCase testCase : block.cases) {
                tests.add(DynamicTest.dynamicTest(displayName(baseName, block, testCase),
                        () -> runner.run(block, testCase)));
            }
        }
        tests.add(DynamicTest.dynamicTest(baseName + ": rule coverage",
                () -> LOG.info(coverageReport(baseName, runner.coverage()))));
        return tests;
    }

    /** The one failing test standing in for a file that cannot run. */
    private static List<DynamicTest> failing(String name, String why) {
        List<DynamicTest> tests = new ArrayList<>();
        tests.add(DynamicTest.dynamicTest(name, () -> {
            throw new AssertionError(why);
        }));
        return tests;
    }

    private static String displayName(String baseName, DecisionTests block, TestCase testCase) {
        StringBuilder sb = new StringBuilder();
        if (testCase.scenario != null && !testCase.scenario.trim().isEmpty()) {
            sb.append(testCase.scenario).append(" | ");
        }
        return sb.append(baseName).append(':').append(block.decision)
                .append(" → ").append(testCase.inputsAsMap(block.inputColumns))
                .append(" = ").append(testCase.expected.size() == 1
                        ? String.valueOf(testCase.expected.get(0)) : String.valueOf(testCase.expected))
                .toString();
    }

    /** The coverage of one file as YAML: per decision table, then a summary. */
    private static String coverageReport(String baseName, List<CaseRunner.RuleCoverage> coverage) {
        Map<String, Object> report = new LinkedHashMap<>();
        int total = 0;
        int covered = 0;
        for (CaseRunner.RuleCoverage table : coverage) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("totalRules", table.rules.size());
            one.put("coveredRules", table.covered.size());
            one.put("coverage", table.ratio());
            one.put("uncoveredRules", table.uncovered);
            report.put(table.decision, one);
            total += table.rules.size();
            covered += table.covered.size();
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalRules", total);
        summary.put("coveredRules", covered);
        summary.put("coverage", total == 0 ? 1.0 : (double) covered / total);
        report.put("_summary", summary);

        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        return "DMN rule coverage of " + baseName + ":\n" + new Yaml(options).dump(report);
    }

    private static String read(Path file) {
        try {
            return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("could not read " + file, e);
        }
    }

    private static String stripExtension(String filename) {
        int idx = filename.lastIndexOf('.');
        return idx == -1 ? filename : filename.substring(0, idx);
    }
}
