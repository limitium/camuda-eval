package limitium.art.camunda.evaluator;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What an evaluation reports: its result, whether it matched, and every table it went through. */
class EvaluationTest {

    private static final String HEAD = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<definitions xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\" id=\"D\" name=\"D\" namespace=\"x\">\n";

    /** A one-input, one-output table named by its id. */
    static String table(String id, String hitPolicy, String typeRef, String input, String rules) {
        return HEAD + decision(id, "", hitPolicy, typeRef, input, "out", rules) + "</definitions>\n";
    }

    static String decision(String id, String requires, String hitPolicy, String typeRef, String input, String output,
                           String rules) {
        return "  <decision id=\"" + id + "\" name=\"" + id + " table\">" + requires
                + "<decisionTable id=\"" + id + "_t\" hitPolicy=\"" + hitPolicy + "\">\n"
                + "    <input id=\"" + id + "_i\"><inputExpression id=\"" + id + "_ie\" typeRef=\"" + typeRef + "\"><text>"
                + input + "</text></inputExpression></input>\n"
                + "    <output id=\"" + id + "_o\" name=\"" + output + "\" typeRef=\"string\"/>\n"
                + rules + "  </decisionTable></decision>\n";
    }

    static String rule(String id, String inputEntry, String outputEntry) {
        return "    <rule id=\"" + id + "\"><inputEntry id=\"" + id + "_in\"><text>" + inputEntry + "</text></inputEntry>"
                + "<outputEntry id=\"" + id + "_out\"><text>" + outputEntry + "</text></outputEntry></rule>\n";
    }

    static final String LITERAL = HEAD
            + "  <decision id=\"Greeting\" name=\"Greeting\"><variable name=\"greeting\" typeRef=\"string\"/>"
            + "<literalExpression id=\"le\"><text>\"Hello \" + name</text></literalExpression></decision>\n"
            + "</definitions>\n";

    /** Tier gives a tier from spend; Discount reads the tier. */
    static final String CHAIN = HEAD
            + decision("Tier", "", "FIRST", "number", "spend", "tier",
            rule("gold", "&gt;= 1000", "\"gold\"") + rule("standard", "-", "\"standard\""))
            + decision("Discount", "<informationRequirement id=\"req\"><requiredDecision href=\"#Tier\"/></informationRequirement>",
            "FIRST", "string", "tier", "discount", rule("goldDiscount", "\"gold\"", "\"15%\""))
            + "</definitions>\n";

    private final DmnEvaluator evaluator = new DmnEvaluator();

    @Test
    void typedResultsComeBackAsTheEngineGivesThem() {
        String dmn = resource();
        assertEquals(Boolean.TRUE, evaluator.loadRuleFromString(dmn, "BoolDecision")
                .evaluate(Collections.singletonMap("flag", "yes")).result().getSingleEntry());
        Object number = evaluator.loadRuleFromString(dmn, "NumDecision")
                .evaluate(Collections.singletonMap("n", 0)).result().getSingleEntry();
        assertEquals(0, new java.math.BigDecimal("123").compareTo(new java.math.BigDecimal(number.toString())));
    }

    @Test
    @DisplayName("a chain whose last table misses reports the miss, and what the tables before it did")
    void aChainWhoseLastTableMisses() {
        Evaluation evaluation = evaluator.loadRuleFromString(CHAIN, "Discount")
                .evaluate(Collections.singletonMap("spend", 10));
        assertFalse(evaluation.matched(), "Discount has no rule for standard");
        assertTrue(evaluation.result().isEmpty());
        assertEquals(Arrays.asList("Tier", "Discount"), new ArrayList<String>(evaluation.matchedRules().keySet()),
                "every table, in the order they ran");
        assertEquals(Collections.singletonList("standard"), evaluation.matchedRules("Tier"));
        assertEquals(Collections.singletonList(Collections.<String, Object>singletonMap("tier", "standard")),
                evaluation.resultsOf("Tier"), "what a table on the way gave, without evaluating it again");
        assertNull(evaluation.resultsOf("Elsewhere"));
    }

    @Test
    void aMatchingChain() {
        Evaluation evaluation = evaluator.loadRuleFromString(CHAIN, "Discount")
                .evaluate(Collections.singletonMap("spend", 5000));
        assertTrue(evaluation.matched());
        assertEquals("15%", evaluation.result().getSingleEntry());
        assertEquals(Collections.singletonList("goldDiscount"), evaluation.matchedRules("Discount"));
        assertEquals(Collections.singletonList("gold"), evaluation.matchedRules("Tier"));
    }

    @Test
    @DisplayName("a literal expression always gives its value, so it always matches")
    void aLiteralExpression() {
        Evaluation evaluation = evaluator.loadRuleFromString(LITERAL, "Greeting")
                .evaluate(Collections.singletonMap("name", "Ana"));
        assertTrue(evaluation.matched());
        assertEquals("Hello Ana", evaluation.result().getSingleEntry());
        assertTrue(evaluation.matchedRules().isEmpty(), "a literal expression has no rules");
        assertTrue(evaluation.toJson().contains("Hello Ana"), evaluation.toJson());
    }

    @Test
    @DisplayName("null is a value the engine evaluates; a missing variable is not")
    void explicitNullIsAValue() {
        String dmn = table("Null", "FIRST", "string", "region",
                rule("none", "null", "\"no region\"") + rule("some", "-", "\"a region\""));
        Map<String, Object> inputs = new HashMap<String, Object>();
        inputs.put("region", null);
        assertEquals("no region", evaluator.loadRuleFromString(dmn, "Null").evaluate(inputs).result().getSingleEntry());
    }

    @Test
    @DisplayName("the history is JSON on request: the inputs read and the rules that matched with their outputs")
    void historyAsJson() {
        String json = evaluator.loadRuleFromString(CHAIN, "Discount")
                .evaluate(Collections.singletonMap("spend", 5000)).toJson();
        assertTrue(json.startsWith("{\"decision\":\"Discount\",\"events\":[{\"decisionTable\":\"Tier\""), json);
        assertTrue(json.contains("\"ruleId\":\"gold\",\"outputs\":{\"tier\":\"gold\"}"), json);
        assertTrue(json.contains("\"inputs\":{\"Tier_i\":5000}"), "an input without a label is named by its id: " + json);
    }

    @Test
    @DisplayName("one evaluator serves many threads, each getting its own evaluation's rules")
    void oneEvaluatorManyThreads() throws Exception {
        final DmnEvaluator.DmnDecisionEvaluator discount = evaluator.loadRuleFromString(CHAIN, "Discount");
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Boolean>> results = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 400; i++) {
                final int spend = i % 2 == 0 ? 5000 : 10;
                results.add(pool.submit(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        Evaluation evaluation = discount.evaluate(Collections.singletonMap("spend", spend));
                        String expectedTier = spend >= 1000 ? "gold" : "standard";
                        return evaluation.matchedRules("Tier").equals(Collections.singletonList(expectedTier))
                                && evaluation.matched() == (spend >= 1000);
                    }
                }));
            }
            for (Future<Boolean> result : results) {
                assertTrue(result.get(), "an evaluation saw another thread's rules");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private String resource() {
        try (java.io.InputStream in = getClass().getClassLoader().getResourceAsStream("typed-decisions.dmn")) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int n; (n = in.read(buffer)) > 0; ) {
                out.write(buffer, 0, n);
            }
            return new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
