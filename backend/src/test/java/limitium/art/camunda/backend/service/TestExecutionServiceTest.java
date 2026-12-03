package limitium.art.camunda.backend.service;

import limitium.art.camunda.evaluator.DmnSafety;
import limitium.art.camunda.evaluator.Evaluation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Evaluations and runs asked for on a request go to the run executor and are waited for only so long. */
class TestExecutionServiceTest {

    static final String DMN = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<definitions xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\" id=\"D\" name=\"D\" namespace=\"x\">\n"
            + "  <decision id=\"Size\" name=\"Size\"><decisionTable id=\"S\" hitPolicy=\"FIRST\">\n"
            + "    <input id=\"si\"><inputExpression id=\"sie\" typeRef=\"number\"><text>amount</text></inputExpression></input>\n"
            + "    <output id=\"so\" name=\"size\" typeRef=\"string\"/>\n"
            + "    <rule id=\"big\"><inputEntry id=\"bi\"><text>&gt; 1000</text></inputEntry><outputEntry id=\"bo\"><text>\"big\"</text></outputEntry></rule>\n"
            + "  </decisionTable></decision>\n"
            + "</definitions>\n";

    static final String SPEC = "tests:\n"
            + "  - decision: Size\n"
            + "    columns: [scenario, amount, \"=> size\"]\n"
            + "    rows:\n"
            + "      - [big, 5000, big]\n"
            + "      - [nothing for small, 10, ~]\n";

    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void stop() {
        release.countDown();
        executor.shutdownNow();
    }

    /** Keeps the executor's one worker busy until the test ends, as a runaway expression would. */
    private void occupyTheWorker() throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1);
        executor.submit(() -> {
            started.countDown();
            release.await();
            return null;
        });
        started.await();
    }

    @Test
    @DisplayName("an evaluation runs on the run executor and comes back with what matched")
    void evaluatesOnTheExecutor() {
        TestExecutionService service = new TestExecutionService(executor, 10, 10);
        Evaluation evaluation = service.evaluate(DMN, "Size", Map.of("amount", 5000));
        assertEquals("big", evaluation.result().getSingleEntry());
        assertEquals(1, executor.getCompletedTaskCount());
        assertFalse(service.evaluate(DMN, "Size", Map.of("amount", 1)).matched());
    }

    @Test
    @DisplayName("an evaluation that does not finish in time frees the request with a reason")
    void anEvaluationIsWaitedForOnlySoLong() throws Exception {
        occupyTheWorker();
        TestExecutionService service = new TestExecutionService(executor, 1, 10);
        long start = System.nanoTime();
        TestExecutionService.TimeLimitExceeded late = assertThrows(TestExecutionService.TimeLimitExceeded.class,
                () -> service.evaluate(DMN, "Size", Map.of("amount", 5000)));
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) < 5, "waited about the limit, not forever");
        assertTrue(late.getMessage().contains("within 1 s"), late.getMessage());
    }

    @Test
    void aTestRunIsWaitedForOnlySoLong() throws Exception {
        occupyTheWorker();
        TestExecutionService service = new TestExecutionService(executor, 10, 1);
        assertThrows(TestExecutionService.TimeLimitExceeded.class, () -> service.runYamlTestsWithinLimit(DMN, SPEC));
    }

    @Test
    @DisplayName("a full executor is said plainly, not left to time out")
    void aFullExecutorIsBusy() throws Exception {
        occupyTheWorker();
        executor.submit(() -> null); // fills the one queue slot
        TestExecutionService service = new TestExecutionService(executor, 10, 10);
        IllegalStateException busy = assertThrows(IllegalStateException.class,
                () -> service.evaluate(DMN, "Size", Map.of("amount", 5000)));
        assertTrue(busy.getMessage().contains("busy"), busy.getMessage());
    }

    @Test
    void aRunWithinTheLimitGivesItsResults() {
        var stats = new TestExecutionService(executor, 10, 10).runYamlTestsWithinLimit(DMN, SPEC);
        assertEquals(2, stats.passedTests, String.valueOf(stats.results.get(stats.results.size() - 1).errorMessage));
        assertEquals(1, stats.coverageStats.totalRules);
    }

    @Test
    @DisplayName("a DMN in another expression language is refused, whether evaluated or tested")
    void onlyFeelRuns() {
        String juel = DMN.replace("<outputEntry id=\"bo\">", "<outputEntry id=\"bo\" expressionLanguage=\"juel\">");
        TestExecutionService service = new TestExecutionService();
        assertThrows(DmnSafety.NonFeelExpressionException.class, () -> service.evaluate(juel, "Size", Map.of("amount", 5000)));
        assertThrows(DmnSafety.NonFeelExpressionException.class, () -> service.runYamlTests(juel, SPEC, null));
    }
}
