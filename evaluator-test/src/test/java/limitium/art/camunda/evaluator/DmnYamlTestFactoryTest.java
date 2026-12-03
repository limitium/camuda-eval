package limitium.art.camunda.evaluator;

import limitium.art.camunda.evaluator.junit.DmnYamlTestFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class DmnYamlTestFactoryTest {

    @TestFactory
    Stream<DynamicTest> dmnTests() throws Exception {
        List<DynamicTest> tests = DmnYamlTestFactory.from(Paths.get("src/test/resources"), Paths.get("src/test/resources"))
                .collect(Collectors.toList());
        // chain-decision: 4 cases; movie-decision: 4; typed-decision: 5; and a coverage report per file.
        assertEquals(16, tests.size(), names(tests));
        return tests.stream();
    }

    @Test
    @DisplayName("a spec that does not match its tables is one failing test saying why")
    void aMismatchedSpecIsOneFailingTest(@TempDir Path dir) throws Exception {
        Files.copy(Paths.get("src/test/resources/chain-decision.dmn"), dir.resolve("pricing.dmn"));
        Files.write(dir.resolve("pricing.yaml"), ("tests:\n"
                + "  - decision: Discount\n"
                + "    columns: [scenario, spent, \"=> discount\"]\n"
                + "    rows:\n"
                + "      - [typo, 2000, \"15%\"]\n").getBytes(StandardCharsets.UTF_8));

        List<DynamicTest> tests = DmnYamlTestFactory.from(dir).collect(Collectors.toList());
        assertEquals(1, tests.size(), names(tests));
        AssertionError error = assertThrows(AssertionError.class, () -> tests.get(0).getExecutable().execute());
        assertTrue(error.getMessage().contains("'spent'"), error.getMessage());
    }

    @Test
    @DisplayName("a literal expression in the file does not cost the tables their coverage report")
    void coverageIsReportedAlongsideALiteralExpression() throws Throwable {
        List<DynamicTest> tests = DmnYamlTestFactory.from(Paths.get("src/test/resources"))
                .filter(t -> t.getDisplayName().contains("chain-decision"))
                .collect(Collectors.toList());
        List<String> logged = new ArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                logged.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger log = Logger.getLogger(DmnYamlTestFactory.class.getName());
        log.addHandler(capture);
        try {
            for (DynamicTest test : tests) {
                test.getExecutable().execute();
            }
        } finally {
            log.removeHandler(capture);
        }
        assertEquals(1, logged.size(), logged.toString());
        String report = logged.get(0);
        assertTrue(report.contains("Tier:") && report.contains("Discount:"), report);
        assertTrue(report.contains("coveredRules: 3"), "every tier was reached: " + report);
        assertTrue(!report.contains("Label"), "a literal expression has no rules to cover: " + report);
    }

    private static String names(List<DynamicTest> tests) {
        return tests.stream().map(DynamicTest::getDisplayName).collect(Collectors.joining("\n"));
    }
}
