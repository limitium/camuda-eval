package limitium.art.camunda.backend.service;

import limitium.art.camunda.backend.model.CoverageStatistics;
import limitium.art.camunda.backend.model.DecisionCoverage;
import limitium.art.camunda.backend.model.TestResult;
import limitium.art.camunda.backend.model.TestStatistics;
import limitium.art.camunda.evaluator.DmnEvaluator;
import limitium.art.camunda.evaluator.Evaluation;
import limitium.art.camunda.evaluator.testspec.CaseRunner;
import limitium.art.camunda.evaluator.testspec.ChainScope;
import limitium.art.camunda.evaluator.testspec.DecisionTests;
import limitium.art.camunda.evaluator.testspec.TestCase;
import limitium.art.camunda.evaluator.testspec.TestSpec;
import limitium.art.camunda.evaluator.testspec.TestSpecReader;
import limitium.art.camunda.evaluator.testspec.TestSpecValidator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Evaluates decisions and runs the YAML test cases paired with a DMN file, reporting pass/fail and
 * rule coverage. Every case's verdict comes from the evaluator's {@link CaseRunner}, the same one
 * JUnit runs, so the editor, the gate and a build never disagree about a case.
 *
 * <p>Working from strings is what lets a merge candidate that exists only in memory be tested
 * without materialising it into a working tree.
 *
 * <p>Work asked for on a request thread (an evaluation, the gate's runs) goes to the bounded run
 * executor and is waited for only so long: one FEEL expression such as
 * {@code for i in 1..100000000 return i} must not hold a request forever. The engine cannot be
 * interrupted, so such an expression still occupies its worker until it ends; the limit frees the
 * request and the executor's bound keeps the damage to its share of the cores.
 */
@Service
public class TestExecutionService {

    private static final Consumer<String> NO_LOG = line -> { };

    /** Thread-safe and costly to build, so one serves every run and evaluation. */
    private final DmnEvaluator evaluator = new DmnEvaluator();
    /** Null: work runs on the caller's thread, without a time limit. */
    private final ExecutorService executor;
    private final long evaluationTimeoutSeconds;
    private final long testsTimeoutSeconds;

    /** Runs everything on the caller's thread with no time limit: for tests and tools. */
    public TestExecutionService() {
        this(null, 0, 0);
    }

    /**
     * @param executor                 the bounded executor test runs share
     * @param evaluationTimeoutSeconds how long a request waits for one evaluation; 0 waits as long as it takes
     * @param testsTimeoutSeconds      how long the gate waits for one domain's tests; 0 waits as long as it takes
     */
    @Autowired
    public TestExecutionService(ExecutorService executor,
                                @Value("${dmn.evaluation.timeout-seconds:10}") long evaluationTimeoutSeconds,
                                @Value("${dmn.tests.timeout-seconds:120}") long testsTimeoutSeconds) {
        this.executor = executor;
        this.evaluationTimeoutSeconds = evaluationTimeoutSeconds;
        this.testsTimeoutSeconds = testsTimeoutSeconds;
    }

    /** Work that did not finish within its time limit; the caller stopped waiting for it. */
    public static class TimeLimitExceeded extends RuntimeException {
        public TimeLimitExceeded(String message) {
            super(message);
        }
    }

    // --- one evaluation --------------------------------------------------------------------------

    /**
     * Evaluates one decision of the given content, saved or not. Values supplied for what a required
     * decision gives replace that decision: the chain runs from there.
     *
     * @param inputs values by name; a null value is FEEL's null, a missing one cannot be read
     * @throws TimeLimitExceeded after {@code dmn.evaluation.timeout-seconds}
     */
    public Evaluation evaluate(String dmnXml, String decision, Map<String, ?> inputs) {
        Map<String, ?> values = inputs == null ? Collections.<String, Object>emptyMap() : inputs;
        return withinLimit(() -> {
            String scoped = ChainScope.cutXml(dmnXml, decision, values.keySet());
            return evaluator.loadRuleFromString(scoped, decision).evaluate(values);
        }, evaluationTimeoutSeconds, "evaluating " + decision);
    }

    // --- test runs -------------------------------------------------------------------------------

    /**
     * {@link #runYamlTests} on the run executor, waiting at most {@code dmn.tests.timeout-seconds}:
     * for a caller on a request thread.
     *
     * @throws TimeLimitExceeded when the tests did not finish in time
     */
    public TestStatistics runYamlTestsWithinLimit(String dmnXml, String yamlContent) {
        return withinLimit(() -> runYamlTests(dmnXml, yamlContent, null), testsTimeoutSeconds, "the tests");
    }

    /**
     * Runs the cases in {@code yamlContent} against {@code dmnXml} on the caller's thread. Progress is
     * streamed to {@code log}.
     *
     * @throws IllegalStateException when the cases do not match the tables
     */
    public TestStatistics runYamlTests(String dmnXml, String yamlContent, Consumer<String> log) {
        Consumer<String> out = log != null ? log : NO_LOG;

        // A spec that no longer matches the table would otherwise fail deep inside evaluation with
        // a message about a missing decision key. Say what is actually wrong, before running anything.
        List<TestSpecValidator.Problem> problems = TestSpecValidator.validate(dmnXml, yamlContent);
        for (TestSpecValidator.Problem problem : problems) {
            out.accept("  " + problem.severity + " " + problem.message);
        }
        if (TestSpecValidator.hasErrors(problems)) {
            throw new IllegalStateException(TestSpecValidator.errorSummary(problems));
        }

        TestSpec spec = TestSpecReader.read(yamlContent);
        CaseRunner runner = new CaseRunner(evaluator, dmnXml);

        int totalTests = spec.caseCount();
        out.accept("Found " + totalTests + " test cases across " + spec.decisions.size() + " decisions.");

        List<TestResult> results = new ArrayList<>();
        int index = 0;
        Map<String, Integer> setsSeen = new HashMap<>();
        for (DecisionTests decision : spec.decisions) {
            // A table may have several test sets (alone, with part of its chain, with all of it);
            // numbering them keeps every case's name unique.
            long sets = spec.decisions.stream().filter(d -> d.decision.equals(decision.decision)).count();
            int set = setsSeen.merge(decision.decision, 1, Integer::sum);
            String label = sets > 1 ? decision.decision + " #" + set : decision.decision;
            for (TestCase testCase : decision.cases) {
                index++;
                String testName = testCase.scenario == null || testCase.scenario.trim().isEmpty()
                        ? label
                        : label + " / " + testCase.scenario;
                out.accept("Running test " + index + "/" + totalTests + ": " + testName);

                long startTime = System.currentTimeMillis();
                boolean passed = false;
                String errorMessage = null;
                try {
                    runner.run(decision, testCase);
                    passed = true;
                    out.accept("  ✓ PASSED");
                } catch (Throwable t) {
                    errorMessage = formatExceptionWithCauses(t);
                    out.accept("  ✗ FAILED");
                    out.accept("    " + errorMessage);
                }
                results.add(new TestResult(testName, passed,
                        errorMessage, System.currentTimeMillis() - startTime));
            }
        }

        int passedTests = (int) results.stream().filter(r -> r.passed).count();
        int failedTests = totalTests - passedTests;
        int coveragePercent = totalTests > 0 ? (passedTests * 100) / totalTests : 0;

        return new TestStatistics(totalTests, passedTests, failedTests, coveragePercent, results, coverageOf(runner));
    }

    /** Every decision table with rules, and which of them the cases reached. */
    private static CoverageStatistics coverageOf(CaseRunner runner) {
        Map<String, DecisionCoverage> decisions = new LinkedHashMap<>();
        int totalRules = 0;
        int coveredRules = 0;
        for (CaseRunner.RuleCoverage table : runner.coverage()) {
            decisions.put(table.decision, new DecisionCoverage(table.rules.size(), table.covered.size(),
                    table.ratio(), new ArrayList<>(table.uncovered)));
            totalRules += table.rules.size();
            coveredRules += table.covered.size();
        }
        double overall = totalRules == 0 ? 1.0 : ((double) coveredRules / totalRules);
        return new CoverageStatistics(totalRules, coveredRules, overall, decisions);
    }

    // --- running within a limit ------------------------------------------------------------------

    private <T> T withinLimit(Supplier<T> work, long seconds, String what) {
        if (executor == null) {
            return work.get();
        }
        Callable<T> task = work::get;
        Future<T> future;
        try {
            future = executor.submit(task);
        } catch (RejectedExecutionException e) {
            throw new IllegalStateException("the server is busy running other tests; try again shortly", e);
        }
        try {
            return seconds > 0 ? future.get(seconds, TimeUnit.SECONDS) : future.get();
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new TimeLimitExceeded(what + " did not finish within " + seconds
                    + " s: an expression may not end, such as a loop over a huge range");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new IllegalStateException(cause);
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for " + what, e);
        }
    }

    // --- errors in words -------------------------------------------------------------------------

    /** Builds a concise cause chain, so a parse error reports its root rather than a bare wrapper. */
    public static String formatExceptionWithCauses(Throwable throwable) {
        if (throwable == null) return "Unknown error";
        StringBuilder sb = new StringBuilder();
        Throwable current = throwable;
        for (int depth = 0; current != null && depth < 6; depth++) {
            if (depth > 0) sb.append(" -> ");
            sb.append(current.getClass().getSimpleName());
            String message = current.getMessage();
            if (message != null && !message.isBlank()) {
                sb.append(": ").append(message);
            }
            current = current.getCause();
        }
        return sb.toString();
    }

    /** The engine's own words: the message of the deepest cause, rather than of the wrappers around it. */
    public static String rootMessage(Throwable throwable) {
        Throwable root = throwable;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage() != null ? root.getMessage() : throwable.getMessage();
        return message == null ? root.getClass().getSimpleName() : message;
    }
}
