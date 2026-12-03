package limitium.art.camunda.backend.lifecycle;

import limitium.art.camunda.backend.config.GitProperties;
import limitium.art.camunda.backend.git.GitRuleStore;
import limitium.art.camunda.backend.service.TestExecutionService;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The gate runs each domain's tests on the run executor, and a domain that does not finish fails it. */
class TestGateTest {

    private static final String DMN = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<definitions id=\"Defs\" name=\"Defs\" namespace=\"x\" xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\">\n"
            + "  <decision id=\"Pricing\" name=\"Pricing\"><decisionTable id=\"DT\" hitPolicy=\"UNIQUE\">\n"
            + "    <input id=\"in\"><inputExpression id=\"ie\" typeRef=\"number\"><text>amount</text></inputExpression></input>\n"
            + "    <output id=\"out\" name=\"discount\" typeRef=\"string\"/>\n"
            + "    <rule id=\"r1\"><inputEntry id=\"e1\"><text>-</text></inputEntry><outputEntry id=\"e2\"><text>\"5%\"</text></outputEntry></rule>\n"
            + "  </decisionTable></decision>\n</definitions>\n";
    private static final String SPEC = "tests:\n  - decision: Pricing\n    columns: [scenario, amount, \"=> discount\"]\n"
            + "    rows:\n      - [any, 10, \"5%\"]\n";

    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    private final CountDownLatch release = new CountDownLatch(1);
    private GitRuleStore store;

    @BeforeEach
    void setUp() throws Exception {
        GitProperties properties = new GitProperties();
        properties.setEnabled(true);
        store = new GitRuleStore(properties, Path.of("build/tmp/test-gate", String.valueOf(System.nanoTime())).resolve("ws"));
        store.initialise();
        Path main = store.mainCheckout();
        try (Git git = Git.open(main.toFile())) {
            git.checkout().setName("main").call();
            Files.writeString(main.resolve("dmn/pricing.dmn"), DMN);
            Files.writeString(main.resolve("yaml/pricing.yaml"), SPEC);
            git.add().addFilepattern(".").call();
            git.commit().setMessage("pricing").call();
        }
    }

    @AfterEach
    void stop() {
        release.countDown();
        executor.shutdownNow();
    }

    @Test
    @DisplayName("each domain's tests run on the run executor, not on the asking thread")
    void runsOnTheExecutor() throws Exception {
        TestGate gate = new TestGate(store, new TestExecutionService(executor, 10, 10));
        TestGate.Report report = gate.run("main");
        assertTrue(report.passed, String.valueOf(report.domains.get(0).error));
        assertEquals(1, report.total);
        assertEquals(1, executor.getCompletedTaskCount());
    }

    @Test
    @DisplayName("a domain whose tests do not finish in time fails the gate, saying so")
    void aDomainThatDoesNotFinishFailsTheGate() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        executor.submit(() -> {
            started.countDown();
            release.await();
            return null;
        });
        started.await();
        TestGate gate = new TestGate(store, new TestExecutionService(executor, 10, 1));
        TestGate.Report report = gate.run("main");
        assertFalse(report.passed);
        String error = report.domains.get(0).error;
        assertTrue(error != null && error.contains("did not finish within 1 s"), String.valueOf(error));
        assertEquals(1, report.failed);
    }
}
