package limitium.art.camunda.evaluator;

import org.camunda.bpm.dmn.engine.DmnDecisionResult;
import org.camunda.bpm.dmn.engine.delegate.DmnDecisionEvaluationEvent;
import org.camunda.bpm.dmn.engine.delegate.DmnDecisionLiteralExpressionEvaluationEvent;
import org.camunda.bpm.dmn.engine.delegate.DmnDecisionLogicEvaluationEvent;
import org.camunda.bpm.dmn.engine.delegate.DmnDecisionTableEvaluationEvent;
import org.camunda.bpm.dmn.engine.delegate.DmnEvaluatedDecisionRule;
import org.camunda.bpm.dmn.engine.delegate.DmnEvaluatedInput;
import org.camunda.bpm.dmn.engine.delegate.DmnEvaluatedOutput;
import org.camunda.bpm.engine.variable.value.TypedValue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One evaluation of a decision: what it gave, whether it matched, and what every decision on the way
 * did.
 *
 * <p>Evaluating a decision evaluates the decisions it requires first. All of them are reported here in
 * the order they ran, so a caller can check a step of the chain, point at the rules that matched, or
 * count coverage, without evaluating anything twice.
 *
 * <p>No rule matching is an answer, not an error: {@link #matched()} is false and the result is
 * whatever the table gives for that, usually nothing.
 */
public final class Evaluation {

    private final String decisionKey;
    private final DmnDecisionResult result;
    private final DmnDecisionEvaluationEvent event;

    Evaluation(String decisionKey, DmnDecisionResult result, DmnDecisionEvaluationEvent event) {
        if (event == null) {
            throw new IllegalStateException("the engine reported no evaluation of decision '" + decisionKey + "'");
        }
        this.decisionKey = decisionKey;
        this.result = result;
        this.event = event;
    }

    /** The decision that was evaluated. */
    public String decisionKey() {
        return decisionKey;
    }

    /** What the decision gave, as the engine returns it. */
    public DmnDecisionResult result() {
        return result;
    }

    /** The engine's own account of the evaluation, for anything not offered here. */
    public DmnDecisionEvaluationEvent event() {
        return event;
    }

    /**
     * Whether the decision itself matched: a table had at least one rule matching, a literal expression
     * always gives its value. What the decisions it requires did does not count.
     */
    public boolean matched() {
        DmnDecisionLogicEvaluationEvent own = event.getDecisionResult();
        return !(own instanceof DmnDecisionTableEvaluationEvent)
                || !((DmnDecisionTableEvaluationEvent) own).getMatchingRules().isEmpty();
    }

    /**
     * The rules that decided, by decision, for every table the evaluation went through, in the order
     * they ran (required decisions first). A table no rule matched maps to an empty list. Rules are as
     * the hit policy left them: under "first" only the first match.
     */
    public Map<String, List<String>> matchedRules() {
        Map<String, List<String>> matched = new LinkedHashMap<String, List<String>>();
        for (DmnDecisionLogicEvaluationEvent step : steps()) {
            if (step instanceof DmnDecisionTableEvaluationEvent) {
                List<String> ids = new ArrayList<String>();
                for (DmnEvaluatedDecisionRule rule : ((DmnDecisionTableEvaluationEvent) step).getMatchingRules()) {
                    ids.add(rule.getId());
                }
                matched.put(step.getDecision().getKey(), Collections.unmodifiableList(ids));
            }
        }
        return Collections.unmodifiableMap(matched);
    }

    /** The rules of one decision that decided; empty when none matched or it did not run as a table. */
    public List<String> matchedRules(String decision) {
        List<String> ids = matchedRules().get(decision);
        return ids == null ? Collections.<String>emptyList() : ids;
    }

    /**
     * What one decision of the evaluation gave: one entry per matched rule (or the aggregate of a
     * "collect" table), output name to value, exactly as the engine passes it to the decisions that
     * require it. Null when that decision did not run.
     */
    public List<Map<String, Object>> resultsOf(String decision) {
        if (decisionKey.equals(decision)) {
            return result.getResultList();
        }
        for (DmnDecisionLogicEvaluationEvent step : steps()) {
            if (step.getDecision().getKey().equals(decision)) {
                return resultsOf(step);
            }
        }
        return null;
    }

    /**
     * The evaluation as JSON, for a log or a debugger: per table the inputs it read and the rules that
     * matched with their outputs. Values are the test's own, so this is not logged unless asked for.
     */
    public String toJson() {
        StringBuilder json = new StringBuilder(256);
        json.append("{\"decision\":\"").append(escape(decisionKey)).append("\",\"events\":[");
        boolean firstStep = true;
        for (DmnDecisionLogicEvaluationEvent step : steps()) {
            json.append(firstStep ? "" : ",");
            firstStep = false;
            if (step instanceof DmnDecisionTableEvaluationEvent) {
                appendTable(json, (DmnDecisionTableEvaluationEvent) step);
            } else {
                json.append("{\"decision\":\"").append(escape(step.getDecision().getKey())).append("\",\"outputs\":{");
                appendEntries(json, resultsOf(step).get(0));
                json.append("}}");
            }
        }
        return json.append("]}").toString();
    }

    private List<DmnDecisionLogicEvaluationEvent> steps() {
        List<DmnDecisionLogicEvaluationEvent> steps =
                new ArrayList<DmnDecisionLogicEvaluationEvent>(event.getRequiredDecisionResults());
        steps.add(event.getDecisionResult());
        return steps;
    }

    /** The same shape the engine builds from the event when it hands a result on. */
    private static List<Map<String, Object>> resultsOf(DmnDecisionLogicEvaluationEvent step) {
        List<Map<String, Object>> results = new ArrayList<Map<String, Object>>();
        if (step instanceof DmnDecisionLiteralExpressionEvaluationEvent) {
            DmnDecisionLiteralExpressionEvaluationEvent literal = (DmnDecisionLiteralExpressionEvaluationEvent) step;
            Map<String, Object> entry = new LinkedHashMap<String, Object>();
            entry.put(literal.getOutputName(), valueOf(literal.getOutputValue()));
            results.add(entry);
            return results;
        }
        DmnDecisionTableEvaluationEvent table = (DmnDecisionTableEvaluationEvent) step;
        if (table.getCollectResultName() != null || table.getCollectResultValue() != null) {
            Map<String, Object> entry = new LinkedHashMap<String, Object>();
            entry.put(table.getCollectResultName(), valueOf(table.getCollectResultValue()));
            results.add(entry);
            return results;
        }
        for (DmnEvaluatedDecisionRule rule : table.getMatchingRules()) {
            Map<String, Object> entry = new LinkedHashMap<String, Object>();
            for (DmnEvaluatedOutput output : rule.getOutputEntries().values()) {
                entry.put(output.getOutputName(), valueOf(output.getValue()));
            }
            results.add(entry);
        }
        return results;
    }

    private static Object valueOf(TypedValue value) {
        return value == null ? null : value.getValue();
    }

    private static void appendTable(StringBuilder json, DmnDecisionTableEvaluationEvent table) {
        json.append("{\"decisionTable\":\"").append(escape(table.getDecisionTable().getKey())).append("\",\"inputs\":{");
        boolean first = true;
        for (DmnEvaluatedInput input : table.getInputs()) {
            json.append(first ? "" : ",");
            first = false;
            // An input is named by its label, which is optional; its id is not.
            json.append('"').append(escape(input.getName() != null ? input.getName() : input.getId())).append("\":");
            appendValue(json, valueOf(input.getValue()));
        }
        json.append("},\"matchedRules\":[");
        first = true;
        for (DmnEvaluatedDecisionRule rule : table.getMatchingRules()) {
            json.append(first ? "" : ",");
            first = false;
            json.append("{\"ruleId\":\"").append(escape(rule.getId())).append("\",\"outputs\":{");
            boolean firstOutput = true;
            for (DmnEvaluatedOutput output : rule.getOutputEntries().values()) {
                json.append(firstOutput ? "" : ",");
                firstOutput = false;
                json.append('"').append(escape(output.getOutputName())).append("\":");
                appendValue(json, valueOf(output.getValue()));
            }
            json.append("}}");
        }
        json.append("]}");
    }

    private static void appendEntries(StringBuilder json, Map<String, Object> entries) {
        boolean first = true;
        for (Map.Entry<String, Object> entry : entries.entrySet()) {
            json.append(first ? "" : ",");
            first = false;
            json.append('"').append(escape(entry.getKey())).append("\":");
            appendValue(json, entry.getValue());
        }
    }

    private static void appendValue(StringBuilder json, Object value) {
        if (value == null) {
            json.append("null");
        } else if (value instanceof Boolean || value instanceof Number && isFinite((Number) value)) {
            json.append(value);
        } else {
            json.append('"').append(escape(String.valueOf(value))).append('"');
        }
    }

    /** NaN and the infinities have no JSON number form, so they are written as text. */
    private static boolean isFinite(Number number) {
        return !(number instanceof Double || number instanceof Float) || !Double.isNaN(number.doubleValue())
                && !Double.isInfinite(number.doubleValue());
    }

    private static String escape(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }
}
