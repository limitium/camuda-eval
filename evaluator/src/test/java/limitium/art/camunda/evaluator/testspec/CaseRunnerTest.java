package limitium.art.camunda.evaluator.testspec;

import limitium.art.camunda.evaluator.DmnEvaluator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One verdict per case, decided here for the editor, the gate and JUnit alike. */
class CaseRunnerTest {

    private static final String DMN = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<definitions xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\" id=\"D\" name=\"D\" namespace=\"x\">\n"
            + "  <decision id=\"Size\" name=\"Amount Class\"><decisionTable id=\"S\" hitPolicy=\"FIRST\">\n"
            + "    <input id=\"si\"><inputExpression id=\"sie\" typeRef=\"number\"><text>amount</text></inputExpression></input>\n"
            + "    <output id=\"so\" name=\"size\" typeRef=\"string\"/>\n"
            + "    <rule id=\"s1\"><inputEntry id=\"s1i\"><text>&gt; 1000</text></inputEntry><outputEntry id=\"s1o\"><text>\"big\"</text></outputEntry></rule>\n"
            + "    <rule id=\"s2\"><inputEntry id=\"s2i\"><text>-</text></inputEntry><outputEntry id=\"s2o\"><text>\"small\"</text></outputEntry></rule>\n"
            + "  </decisionTable></decision>\n"
            + "  <decision id=\"Fees\" name=\"Fees\">\n"
            + "    <informationRequirement id=\"r\"><requiredDecision href=\"#Size\"/></informationRequirement>\n"
            + "    <decisionTable id=\"F\" hitPolicy=\"COLLECT\">\n"
            + "    <input id=\"fi\"><inputExpression id=\"fie\" typeRef=\"string\"><text>size</text></inputExpression></input>\n"
            + "    <output id=\"fo\" name=\"fee\" typeRef=\"number\"/>\n"
            + "    <rule id=\"f1\"><inputEntry id=\"f1i\"><text>\"big\"</text></inputEntry><outputEntry id=\"f1o\"><text>10</text></outputEntry></rule>\n"
            + "    <rule id=\"f2\"><inputEntry id=\"f2i\"><text>\"big\"</text></inputEntry><outputEntry id=\"f2o\"><text>5</text></outputEntry></rule>\n"
            + "    <rule id=\"f3\"><inputEntry id=\"f3i\"><text>\"medium\"</text></inputEntry><outputEntry id=\"f3o\"><text>1</text></outputEntry></rule>\n"
            + "  </decisionTable></decision>\n"
            + "  <decision id=\"Route\" name=\"Route\"><decisionTable id=\"R\" hitPolicy=\"FIRST\">\n"
            + "    <input id=\"ri\"><inputExpression id=\"rie\" typeRef=\"string\"><text>region</text></inputExpression></input>\n"
            + "    <input id=\"rj\"><inputExpression id=\"rje\" typeRef=\"string\"><text>channel</text></inputExpression></input>\n"
            + "    <output id=\"ro\" name=\"desk\" typeRef=\"string\"/><output id=\"rp\" name=\"priority\" typeRef=\"number\"/>\n"
            + "    <rule id=\"r1\"><inputEntry id=\"r1i\"><text>null</text></inputEntry><inputEntry id=\"r1j\"><text>-</text></inputEntry>"
            + "<outputEntry id=\"r1o\"><text>\"triage\"</text></outputEntry><outputEntry id=\"r1p\"><text>1</text></outputEntry></rule>\n"
            + "    <rule id=\"r2\"><inputEntry id=\"r2i\"><text>\"EU\"</text></inputEntry><inputEntry id=\"r2j\"><text>-</text></inputEntry>"
            + "<outputEntry id=\"r2o\"><text>\"Lisbon\"</text></outputEntry><outputEntry id=\"r2p\"><text>2</text></outputEntry></rule>\n"
            + "  </decisionTable></decision>\n"
            + "  <decision id=\"Greeting\" name=\"Greeting\"><variable name=\"greeting\" typeRef=\"string\"/>"
            + "<literalExpression id=\"le\"><text>\"Hello \" + name</text></literalExpression></decision>\n"
            + "</definitions>\n";

    private static final DmnEvaluator EVALUATOR = new DmnEvaluator();

    private static DecisionTests block(String decision, List<String> inputs, List<String> outputs, TestCase... cases) {
        return new DecisionTests(decision, inputs, outputs, Arrays.asList(cases));
    }

    private static TestCase row(List<Object> inputs, Object... expected) {
        return new TestCase("case", inputs, Arrays.asList(expected));
    }

    private static String failure(CaseRunner runner, DecisionTests block) {
        AssertionError error = assertThrows(AssertionError.class, () -> runner.run(block, block.cases.get(0)));
        return error.getMessage();
    }

    @Test
    @DisplayName("every step a chain case expects is checked against the table that gives it, from one evaluation")
    void everyStepOfAChain() {
        CaseRunner runner = new CaseRunner(EVALUATOR, DMN);
        runner.run(block("Fees", Arrays.asList("amount"), Arrays.asList("size", "fee")),
                row(Arrays.<Object>asList(5000), "big", Arrays.asList(10, 5)));
        DecisionTests wrongStep = block("Fees", Arrays.asList("amount"), Arrays.asList("size", "fee"),
                row(Arrays.<Object>asList(5000), "small", Arrays.asList(10, 5)));
        assertEquals("size: expected small, Amount Class gave big", failure(runner, wrongStep));
    }

    @Test
    @DisplayName("supplying what a table on the way gives tests the last table alone")
    void aSuppliedStepCutsTheChain() {
        CaseRunner runner = new CaseRunner(EVALUATOR, DMN);
        runner.run(block("Fees", Arrays.asList("size"), Arrays.asList("fee")),
                row(Arrays.<Object>asList("big"), Arrays.asList(10, 5)));
        assertEquals(Collections.singleton("Fees"), runner.matchedRules().keySet(), "Size did not run");
    }

    @Test
    @DisplayName("no rule matching meets ~ and fails anything else, said as such")
    void noRuleMatching() {
        CaseRunner runner = new CaseRunner(EVALUATOR, DMN);
        runner.run(block("Fees", Arrays.asList("size"), Arrays.asList("fee")), row(Arrays.<Object>asList("small"), (Object) null));
        DecisionTests expectsAFee = block("Fees", Arrays.asList("size"), Arrays.asList("fee"),
                row(Arrays.<Object>asList("small"), 3));
        assertEquals("fee: expected 3, but no rule of Fees matched", failure(runner, expectsAFee));
    }

    @Test
    @DisplayName("several matched rules against one value fail in words, naming the list")
    void severalRulesAgainstOneValue() {
        DecisionTests block = block("Fees", Arrays.asList("size"), Arrays.asList("fee"),
                row(Arrays.<Object>asList("big"), 10));
        assertEquals("fee: expected 10, but 2 rules of Fees matched, giving [10, 5] — expect them all as a list, like [A, B]",
                failure(new CaseRunner(EVALUATOR, DMN), block));
    }

    @Test
    @DisplayName("a table with several results is checked result by result, by name")
    void severalOutputsByName() {
        CaseRunner runner = new CaseRunner(EVALUATOR, DMN);
        runner.run(block("Route", Arrays.asList("region", "channel"), Arrays.asList("priority", "desk")),
                row(Arrays.<Object>asList("EU", "web"), 2L, "Lisbon"));
        DecisionTests wrong = block("Route", Arrays.asList("region", "channel"), Arrays.asList("priority", "desk"),
                row(Arrays.<Object>asList("EU", "web"), 2, "Porto"));
        assertEquals("desk: expected Porto, Route gave Lisbon", failure(runner, wrong));
    }

    @Test
    @DisplayName("an empty cell reaches the engine as null, so a rule for null can be tested")
    void anEmptyCellIsNull() {
        new CaseRunner(EVALUATOR, DMN).run(block("Route", Arrays.asList("region", "channel"), Arrays.asList("desk")),
                row(Arrays.<Object>asList(null, "web"), "triage"));
    }

    @Test
    @DisplayName("a value the table reads that no column supplies is null too, as the validator says")
    void anUnsuppliedValueIsNull() {
        new CaseRunner(EVALUATOR, DMN).run(block("Route", Arrays.asList("region"), Arrays.asList("desk")),
                row(Arrays.<Object>asList("EU"), "Lisbon"));
    }

    @Test
    void aLiteralExpression() {
        new CaseRunner(EVALUATOR, DMN).run(block("Greeting", Arrays.asList("name"), Arrays.asList("greeting")),
                row(Arrays.<Object>asList("Ana"), "Hello Ana"));
    }

    @Test
    @DisplayName("a case the engine cannot evaluate is an error, not a failed expectation")
    void anEngineErrorPropagates() {
        DecisionTests block = block("Fees", Arrays.asList("amount"), Arrays.asList("fee"),
                row(Arrays.<Object>asList("not a number"), 1));
        assertThrows(DmnEvaluator.DmnEvaluationException.class,
                () -> new CaseRunner(EVALUATOR, DMN).run(block, block.cases.get(0)));
    }

    @Test
    @DisplayName("coverage lists every rule of every table, and which the cases reached; nothing for a literal")
    void coverage() {
        CaseRunner runner = new CaseRunner(EVALUATOR, DMN);
        runner.run(block("Fees", Arrays.asList("amount"), Arrays.asList("fee")),
                row(Arrays.<Object>asList(5000), Arrays.asList(10, 5)));
        List<CaseRunner.RuleCoverage> coverage = runner.coverage();
        assertEquals(Arrays.asList("Size", "Fees", "Route"), decisions(coverage));
        assertEquals(Arrays.asList("s1"), coverage.get(0).covered);
        assertEquals(Arrays.asList("s2"), coverage.get(0).uncovered);
        assertEquals(Arrays.asList("f1", "f2"), coverage.get(1).covered);
        assertEquals(2.0 / 3, coverage.get(1).ratio(), 1e-9);
        assertEquals(0.0, coverage.get(2).ratio(), 1e-9);
    }

    @Test
    @DisplayName("the file is parsed once per block, and once for all blocks that cut nothing")
    void parsedOncePerBlock() {
        final AtomicInteger parses = new AtomicInteger();
        DmnEvaluator counting = new DmnEvaluator() {
            @Override
            public Map<String, DmnDecisionEvaluator> loadDecisionsFromString(String dmnXml) {
                parses.incrementAndGet();
                return super.loadDecisionsFromString(dmnXml);
            }
        };
        CaseRunner runner = new CaseRunner(counting, DMN);
        DecisionTests whole = block("Fees", Arrays.asList("amount"), Arrays.asList("fee"),
                row(Arrays.<Object>asList(5000), Arrays.asList(10, 5)), row(Arrays.<Object>asList(1), (Object) null));
        DecisionTests route = block("Route", Arrays.asList("region", "channel"), Arrays.asList("desk"),
                row(Arrays.<Object>asList("EU", "web"), "Lisbon"));
        DecisionTests cut = block("Fees", Arrays.asList("size"), Arrays.asList("fee"),
                row(Arrays.<Object>asList("big"), Arrays.asList(10, 5)), row(Arrays.<Object>asList("small"), (Object) null));
        for (DecisionTests block : Arrays.asList(whole, route, cut)) {
            for (TestCase testCase : block.cases) {
                runner.run(block, testCase);
            }
        }
        assertEquals(2, parses.get(), "the file as it is, and the file with Size cut");
    }

    @Test
    void casesRunInParallel() throws Exception {
        final CaseRunner runner = new CaseRunner(EVALUATOR, DMN);
        final DecisionTests block = block("Fees", Arrays.asList("amount"), Arrays.asList("size", "fee"),
                row(Arrays.<Object>asList(5000), "big", Arrays.asList(10, 5)),
                row(Arrays.<Object>asList(1), "small", null));
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            List<Future<Object>> runs = new ArrayList<Future<Object>>();
            for (int i = 0; i < 200; i++) {
                final TestCase testCase = block.cases.get(i % 2);
                runs.add(pool.submit(new Callable<Object>() {
                    @Override
                    public Object call() {
                        runner.run(block, testCase);
                        return null;
                    }
                }));
            }
            for (Future<Object> run : runs) {
                run.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertTrue(runner.matchedRules().get("Size").containsAll(Arrays.asList("s1", "s2")));
    }

    private static List<String> decisions(List<CaseRunner.RuleCoverage> coverage) {
        List<String> ids = new ArrayList<String>();
        for (CaseRunner.RuleCoverage one : coverage) {
            ids.add(one.decision);
        }
        return ids;
    }
}
