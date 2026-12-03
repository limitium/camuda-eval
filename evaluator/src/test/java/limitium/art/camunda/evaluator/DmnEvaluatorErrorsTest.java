package limitium.art.camunda.evaluator;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What loading and evaluating report when something is missing or wrong, and as which type. */
class DmnEvaluatorErrorsTest {

    private final DmnEvaluator evaluator = new DmnEvaluator();

    @Test
    void aMissingFileIsNamedWithItsCause() {
        Path missing = Paths.get("src/test/resources/no-such-file.dmn");
        DmnEvaluator.DmnFileNotFoundException error = assertThrows(DmnEvaluator.DmnFileNotFoundException.class,
                () -> evaluator.loadAllDecisionKeys(missing));
        assertInstanceOf(NoSuchFileException.class, error.getCause());
        assertThrows(DmnEvaluator.DmnFileNotFoundException.class, () -> evaluator.loadRule(missing, "Any"));
        assertThrows(DmnEvaluator.DmnFileNotFoundException.class, () -> evaluator.loadAllRules(missing, "Any"));
    }

    @Test
    @DisplayName("an unknown decision is DmnDecisionNotFoundException for every loader, naming the decisions there are")
    void anUnknownDecision() {
        String dmn = resource("ambiguous-decision.dmn");
        assertThrows(DmnEvaluator.DmnDecisionNotFoundException.class,
                () -> evaluator.loadAllRulesFromString(dmn, "NoSuchDecision"));
        DmnEvaluator.DmnDecisionNotFoundException error = assertThrows(DmnEvaluator.DmnDecisionNotFoundException.class,
                () -> evaluator.loadRuleFromString(dmn, "NoSuchDecision"));
        assertTrue(error.getMessage().contains("AmbiguousDecision"), error.getMessage());
    }

    @Test
    void theFileAndStringLoadersAgree() throws IOException {
        Path file = Paths.get("src/test/resources/typed-decisions.dmn");
        String dmn = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        assertEquals(evaluator.loadAllDecisionKeysFromString(dmn), evaluator.loadAllDecisionKeys(file));
        assertEquals(evaluator.loadAllRulesFromString(dmn, "BoolDecision").get(1).ruleId,
                evaluator.loadAllRules(file, "BoolDecision").get(1).ruleId);
        assertEquals("OK", evaluator.loadRule(file, "StrDecision")
                .evaluate(Collections.singletonMap("x", "anything")).result().getSingleEntry());
    }

    @Test
    @DisplayName("a table without rules has none, rather than being an error")
    void aTableWithoutRulesHasNone() {
        assertTrue(evaluator.loadAllRulesFromString(resource("empty-decision.dmn"), "EmptyDecision").isEmpty());
    }

    @Test
    @DisplayName("a literal expression has no rules, rather than being an error")
    void aLiteralExpressionHasNoRules() {
        assertTrue(evaluator.loadAllRulesFromString(EvaluationTest.LITERAL, "Greeting").isEmpty());
    }

    @Test
    @DisplayName("no rule matching is an answer, not an exception")
    void noRuleMatching() {
        Evaluation evaluation = evaluator.loadRuleFromString(resource("ambiguous-decision.dmn"), "AmbiguousDecision")
                .evaluate(Collections.singletonMap("value", "bar"));
        assertFalse(evaluation.matched());
        assertTrue(evaluation.result().isEmpty());
        assertEquals(Collections.emptyList(), evaluation.matchedRules("AmbiguousDecision"));
    }

    @Test
    @DisplayName("an expression the engine cannot evaluate is DmnEvaluationException, with the engine's error as cause")
    void anExpressionThatFails() {
        DmnEvaluator.DmnDecisionEvaluator decision =
                evaluator.loadRuleFromString(resource("ambiguous-decision.dmn"), "AmbiguousDecision");
        // The input reads a variable that is not there at all, which the engine refuses.
        DmnEvaluator.DmnEvaluationException error = assertThrows(DmnEvaluator.DmnEvaluationException.class,
                () -> decision.evaluate(Collections.<String, Object>emptyMap()));
        assertNotNull(error.getCause());
        assertTrue(error.getMessage().contains("AmbiguousDecision"), error.getMessage());
    }

    @Test
    @DisplayName("a hit policy refusing the matched rules names them as data")
    void aHitPolicyViolationNamesTheRules() {
        String dmn = EvaluationTest.table("Overlap", "UNIQUE", "number", "amount",
                EvaluationTest.rule("small", "&lt; 10", "\"small\"")
                        + EvaluationTest.rule("any", "-", "\"any\""));
        DmnEvaluator.DmnHitPolicyViolationException error = assertThrows(DmnEvaluator.DmnHitPolicyViolationException.class,
                () -> evaluator.loadRuleFromString(dmn, "Overlap").evaluate(Collections.singletonMap("amount", 5)));
        assertEquals("Overlap", error.decisionKey);
        assertEquals("UNIQUE", error.hitPolicy);
        assertEquals(java.util.Arrays.asList("small", "any"), error.ruleIds);
        assertFalse(error.getMessage().contains("DmnEvaluatedDecisionRuleImpl"), error.getMessage());
    }

    private String resource(String name) {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException("no resource " + name);
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int n; (n = in.read(buffer)) > 0; ) {
                out.write(buffer, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
