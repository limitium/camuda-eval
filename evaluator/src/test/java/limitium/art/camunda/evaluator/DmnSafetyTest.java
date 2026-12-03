package limitium.art.camunda.evaluator;

import org.camunda.bpm.dmn.engine.DmnEngine;
import org.camunda.bpm.dmn.engine.impl.DefaultDmnEngineConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Only FEEL runs: other expression languages reach arbitrary Java. */
class DmnSafetyTest {

    /** Reads a system property through reflection: harmless, but proof of arbitrary method calls. */
    private static final String JUEL = "${\"x\".getClass().forName(\"java.lang.System\")"
            + ".getMethod(\"getProperty\", \"x\".getClass()).invoke(null, \"java.version\")}";

    private static String table(String definitionsLanguage, String inputExpression, String inputEntry, String outputEntry) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<definitions xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\" id=\"d\" name=\"d\""
                + " namespace=\"http://camunda.org/schema/1.0/dmn\"" + language(definitionsLanguage) + ">"
                + "<decision id=\"check\" name=\"check\"><decisionTable id=\"t\">"
                + "<input id=\"i\"><inputExpression id=\"ie\" typeRef=\"string\"" + language(inputExpression)
                + "><text>\"any\"</text></inputExpression></input>"
                + "<output id=\"o\" name=\"out\" typeRef=\"string\"/>"
                + "<rule id=\"r\"><inputEntry id=\"ce\"" + language(inputEntry) + "><text>-</text></inputEntry>"
                + "<outputEntry id=\"co\"" + language(outputEntry) + "><text>"
                + (outputEntry == null ? "\"fine\"" : JUEL.replace("\"", "&quot;")) + "</text></outputEntry></rule>"
                + "</decisionTable></decision></definitions>";
    }

    private static String literal(String language, String text) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<definitions xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\" id=\"d\" name=\"d\" namespace=\"x\">"
                + "<decision id=\"check\" name=\"check\"><variable name=\"out\" typeRef=\"string\"/>"
                + "<literalExpression id=\"le\"" + language(language) + "><text>" + text + "</text></literalExpression>"
                + "</decision></definitions>";
    }

    private static String language(String language) {
        return language == null ? "" : " expressionLanguage=\"" + language + "\"";
    }

    private final DmnEvaluator evaluator = new DmnEvaluator();

    @Test
    @DisplayName("a JUEL output entry is refused, naming where, and never runs")
    void juelOutputEntryIsRefused() {
        String dmn = table(null, null, null, "juel");
        DmnSafety.NonFeelExpressionException error = assertThrows(DmnSafety.NonFeelExpressionException.class,
                () -> evaluator.loadRuleFromString(dmn, "check"));
        assertTrue(error.getMessage().contains("outputEntry 'co'"), error.getMessage());
        assertTrue(error.getMessage().contains("'juel'"), error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"juel", "JUEL", "javascript", "groovy", "python", ""})
    @DisplayName("any language but FEEL is refused, wherever the file names it")
    void otherLanguagesAreRefusedEverywhere(String language) {
        assertThrows(DmnSafety.NonFeelExpressionException.class, () -> DmnSafety.requireFeelOnly(table(language, null, null, null)));
        assertThrows(DmnSafety.NonFeelExpressionException.class, () -> DmnSafety.requireFeelOnly(table(null, language, null, null)));
        assertThrows(DmnSafety.NonFeelExpressionException.class, () -> DmnSafety.requireFeelOnly(table(null, null, language, null)));
        assertThrows(DmnSafety.NonFeelExpressionException.class, () -> DmnSafety.requireFeelOnly(literal(language, "1")));
        assertThrows(DmnSafety.NonFeelExpressionException.class,
                () -> evaluator.loadRuleFromString(table(language, null, null, null), "check"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"feel", "FEEL", "http://www.omg.org/spec/FEEL/20140401",
            "http://www.omg.org/spec/DMN/20180521/FEEL/", "https://www.omg.org/spec/DMN/20191111/FEEL/"})
    @DisplayName("every way of naming FEEL that the engine accepts is accepted")
    void feelIsAcceptedHoweverItIsNamed(String language) {
        String dmn = table(language, language, language, null);
        DmnSafety.requireFeelOnly(dmn);
        assertEquals("fine", evaluator.loadRuleFromString(dmn, "check")
                .evaluate(Collections.<String, Object>emptyMap()).result().getSingleEntry());
    }

    @Test
    void plainFeelRuns() {
        assertEquals("fine", evaluator.loadRuleFromString(table(null, null, null, null), "check")
                .evaluate(null).result().getSingleEntry());
        Object sum = evaluator.loadRuleFromString(literal(null, "1 + 2"), "check").evaluate(null).result().getSingleEntry();
        assertEquals("3", sum);
    }

    @Test
    @DisplayName("FEEL's own way out to Java, external functions, stays disabled")
    void feelExternalFunctionsAreDisabled() {
        String external = "{ f: function(k) external { java: { class: \"java.lang.System\","
                + " method signature: \"getProperty(java.lang.String)\" } }, v: f(\"java.version\") }.v";
        DmnEvaluator.DmnDecisionEvaluator decision = evaluator.loadRuleFromString(
                literal(null, external.replace("\"", "&quot;")), "check");
        assertThrows(DmnEvaluator.DmnEvaluationException.class, () -> decision.evaluate(null));
    }

    @Test
    @DisplayName("even past the check, the engine itself runs neither JUEL nor scripts")
    void theEngineRefusesOnItsOwn() {
        DmnEngine engine = DmnSafety.feelOnly(
                (DefaultDmnEngineConfiguration) DefaultDmnEngineConfiguration.createDefaultDmnEngineConfiguration())
                .buildEngine();
        for (String language : new String[]{"juel", "javascript"}) {
            String dmn = table(null, null, null, language);
            Exception refused = assertThrows(Exception.class, () -> engine.evaluateDecision("check",
                    new ByteArrayInputStream(dmn.getBytes(StandardCharsets.UTF_8)), Collections.<String, Object>emptyMap()));
            assertFalse(String.valueOf(refused.getMessage()).contains(System.getProperty("java.version")), language);
        }
    }

    @Test
    void notXmlIsSaidPlainly() {
        assertThrows(IllegalArgumentException.class, () -> DmnSafety.requireFeelOnly("not xml"));
    }
}
