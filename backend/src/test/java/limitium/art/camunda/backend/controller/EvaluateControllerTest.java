package limitium.art.camunda.backend.controller;

import limitium.art.camunda.backend.service.TestExecutionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the try-it panel is told: results, the rules that decided, no match, overlaps and errors. */
class EvaluateControllerTest {

    private static final String DMN = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<definitions xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\" id=\"D\" name=\"D\" namespace=\"x\">\n"
            + "  <decision id=\"Tier\" name=\"Tier\"><decisionTable id=\"T\" hitPolicy=\"FIRST\">\n"
            + "    <input id=\"ti\"><inputExpression id=\"tie\" typeRef=\"number\"><text>spend</text></inputExpression></input>\n"
            + "    <output id=\"to\" name=\"tier\" typeRef=\"string\"/>\n"
            + "    <rule id=\"gold\"><inputEntry id=\"g1\"><text>&gt;= 1000</text></inputEntry><outputEntry id=\"g2\"><text>\"gold\"</text></outputEntry></rule>\n"
            + "    <rule id=\"standard\"><inputEntry id=\"s1\"><text>-</text></inputEntry><outputEntry id=\"s2\"><text>\"standard\"</text></outputEntry></rule>\n"
            + "  </decisionTable></decision>\n"
            + "  <decision id=\"Discount\" name=\"Discount\">\n"
            + "    <informationRequirement id=\"r\"><requiredDecision href=\"#Tier\"/></informationRequirement>\n"
            + "    <decisionTable id=\"DT\" hitPolicy=\"UNIQUE\">\n"
            + "    <input id=\"di\"><inputExpression id=\"die\" typeRef=\"string\"><text>tier</text></inputExpression></input>\n"
            + "    <output id=\"do\" name=\"discount\" typeRef=\"string\"/>\n"
            + "    <rule id=\"goldOnly\"><inputEntry id=\"d1\"><text>\"gold\"</text></inputEntry><outputEntry id=\"d2\"><text>\"15%\"</text></outputEntry></rule>\n"
            + "    <rule id=\"goldToo\"><inputEntry id=\"d3\"><text>\"gold\",\"platinum\"</text></inputEntry><outputEntry id=\"d4\"><text>\"10%\"</text></outputEntry></rule>\n"
            + "  </decisionTable></decision>\n"
            + "</definitions>\n";

    private final EvaluateController controller = new EvaluateController(new TestExecutionService());

    @SuppressWarnings("unchecked")
    private Map<String, Object> evaluate(String dmn, String decision, Map<String, Object> inputs) {
        EvaluateController.EvaluateRequest request = new EvaluateController.EvaluateRequest();
        request.dmnXml = dmn;
        request.decision = decision;
        request.inputs = inputs;
        return (Map<String, Object>) controller.evaluate(request).getBody();
    }

    @Test
    void aMatchNamesTheRulesThatDecided() {
        Map<String, Object> body = evaluate(DMN, "Tier", Map.of("spend", 5000));
        assertEquals(List.of(Map.of("tier", "gold")), body.get("results"));
        assertEquals(List.of(Map.of("decision", "Tier", "rule", "gold")), body.get("matched"));
        assertEquals(false, body.get("noMatch"));
    }

    @Test
    @DisplayName("the last table missing is a miss, even when the table before it matched")
    void aMissAfterAMatch() {
        Map<String, Object> body = evaluate(DMN, "Discount", Map.of("spend", 10));
        assertEquals(true, body.get("noMatch"));
        assertEquals(List.of(), body.get("results"));
        assertEquals(List.of(Map.of("decision", "Tier", "rule", "standard")), body.get("matched"));
        assertNull(body.get("error"));
    }

    @Test
    @DisplayName("rules overlapping under 'only one may match' are named, as data")
    void anOverlapNamesItsRules() {
        Map<String, Object> body = evaluate(DMN, "Discount", Map.of("tier", "gold"));
        assertEquals(List.of("goldOnly", "goldToo"), body.get("overlap"));
        assertTrue(body.containsKey("error") && body.get("error") == null, body.toString());
    }

    @Test
    @DisplayName("a value left blank is sent as null and evaluated as such")
    void blankValuesAreNull() {
        Map<String, Object> inputs = new HashMap<>();
        inputs.put("spend", null);
        Map<String, Object> body = evaluate(DMN, "Tier", inputs);
        assertEquals(List.of(Map.of("tier", "standard")), body.get("results"), String.valueOf(body.get("error")));
    }

    @Test
    void anEngineErrorIsSaidInItsWords() {
        Map<String, Object> body = evaluate(DMN, "Tier", Map.of());
        assertTrue(String.valueOf(body.get("error")).contains("no variable found for name 'spend'"), body.toString());
    }

    @Test
    @DisplayName("a DMN in another expression language is refused, never run")
    void onlyFeel() {
        String juel = DMN.replace("<outputEntry id=\"g2\">", "<outputEntry id=\"g2\" expressionLanguage=\"juel\">");
        Map<String, Object> body = evaluate(juel, "Tier", Map.of("spend", 5000));
        assertTrue(String.valueOf(body.get("error")).contains("only FEEL"), body.toString());
        assertEquals(List.of(), body.get("results"));
    }
}
