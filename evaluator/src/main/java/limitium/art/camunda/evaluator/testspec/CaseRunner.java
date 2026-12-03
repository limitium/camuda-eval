package limitium.art.camunda.evaluator.testspec;

import limitium.art.camunda.evaluator.DmnEvaluator;
import limitium.art.camunda.evaluator.DmnSafety;
import limitium.art.camunda.evaluator.Evaluation;
import limitium.art.camunda.evaluator.diff.DecisionTableReader;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Runs the test cases of one DMN file. The one place a case's verdict is decided, so the editor's
 * runs, the release gate and JUnit ({@code DmnYamlTestFactory}) cannot disagree about one.
 *
 * <p>What a case means:
 * <ul>
 *   <li>Its block's columns decide what runs: supplying what a required decision gives cuts the chain
 *       there (see {@link ChainScope}). A value the running tables read that no column supplies is
 *       null, as an empty cell is.</li>
 *   <li>Every expected output is checked against the decision that gives it, the block's own or one on
 *       the way, all from one evaluation.</li>
 *   <li>Results are read the way DMN gives them: no rule matching gives nothing, which {@code ~}
 *       expects; one rule gives its value; several (collect, rule order, output order) give every value
 *       in order, which a list cell such as {@code [A, B]} expects. Numbers compare by value.</li>
 * </ul>
 *
 * <p>Thread-safe, so cases may run in parallel. A block is prepared once, on its first case: its chain
 * cut and the file parsed, rather than for every case.
 */
public final class CaseRunner {

    /** What a table gives when no rule matched: nothing at all, as opposed to a null value. */
    private static final Object NO_MATCH = new Object();

    private final DmnEvaluator evaluator;
    private final String dmnXml;
    private final Map<String, DecisionTableReader.Table> tables;
    /** The decisions of each version of the file the blocks run; blocks that cut nothing share one. */
    private final ConcurrentMap<String, Map<String, DmnEvaluator.DmnDecisionEvaluator>> parsed =
            new ConcurrentHashMap<String, Map<String, DmnEvaluator.DmnDecisionEvaluator>>();
    /** By identity: two blocks with the same columns are still two blocks. */
    private final ConcurrentMap<DecisionTests, Block> blocks = new ConcurrentHashMap<DecisionTests, Block>();
    private final ConcurrentMap<String, Set<String>> matched = new ConcurrentHashMap<String, Set<String>>();

    /**
     * @param evaluator the engine to run on, shared by any number of runners
     * @param dmnXml    the file the cases test
     * @throws DmnSafety.NonFeelExpressionException when the file uses an expression language other than FEEL
     */
    public CaseRunner(DmnEvaluator evaluator, String dmnXml) {
        DmnSafety.requireFeelOnly(dmnXml);
        this.evaluator = evaluator;
        this.dmnXml = dmnXml;
        this.tables = DecisionTableReader.read(dmnXml);
    }

    /**
     * Runs one case of a block of this file.
     *
     * @throws AssertionError when an expectation is not met, naming the output, what was expected and
     *                        what the table gave
     * @throws RuntimeException when the case cannot be evaluated: the decision is missing, an
     *                          expression fails, a hit policy is violated (see {@link DmnEvaluator})
     */
    public void run(DecisionTests block, TestCase testCase) {
        Block prepared = prepare(block);
        Map<String, Object> inputs = new LinkedHashMap<String, Object>();
        for (String variable : prepared.unsupplied) {
            inputs.put(variable, null);
        }
        inputs.putAll(testCase.inputsAsMap(block.inputColumns));

        Evaluation evaluation = prepared.decision.evaluate(inputs);
        for (Map.Entry<String, List<String>> table : evaluation.matchedRules().entrySet()) {
            matchedIn(table.getKey()).addAll(table.getValue());
        }

        for (int i = 0; i < block.outputColumns.size(); i++) {
            String output = block.outputColumns.get(i);
            Object expected = i < testCase.expected.size() ? testCase.expected.get(i) : null;
            String giver = prepared.givers.get(output);
            String table = prepared.nameOf(giver);
            List<Map<String, Object>> results = evaluation.resultsOf(giver);
            if (results == null) {
                throw new AssertionError(output + ": expected " + shown(expected) + ", but " + table
                        + " did not run: these cases supply what it gives");
            }
            check(expected, valueOf(results, output), output, table);
        }
    }

    /** The rules each decision matched in the cases run so far. */
    public Map<String, Set<String>> matchedRules() {
        Map<String, Set<String>> copy = new LinkedHashMap<String, Set<String>>();
        for (Map.Entry<String, Set<String>> entry : matched.entrySet()) {
            copy.put(entry.getKey(), Collections.unmodifiableSet(entry.getValue()));
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Rule coverage of every decision table of the file by the cases run so far, in document order. A
     * literal expression or a table without rules has nothing to cover and is left out.
     */
    public List<RuleCoverage> coverage() {
        List<RuleCoverage> coverage = new ArrayList<RuleCoverage>();
        for (DecisionTableReader.Table table : tables.values()) {
            if (table.rules.isEmpty()) {
                continue;
            }
            Set<String> hit = matched.containsKey(table.decisionId)
                    ? matched.get(table.decisionId) : Collections.<String>emptySet();
            List<String> rules = new ArrayList<String>();
            List<String> covered = new ArrayList<String>();
            List<String> uncovered = new ArrayList<String>();
            for (DecisionTableReader.Rule rule : table.rules) {
                rules.add(rule.id);
                (hit.contains(rule.id) ? covered : uncovered).add(rule.id);
            }
            coverage.add(new RuleCoverage(table.decisionId, rules, covered, uncovered));
        }
        return coverage;
    }

    /** Which rules of one decision table the cases reached. */
    public static final class RuleCoverage {
        public final String decision;
        /** Every rule, in table order. */
        public final List<String> rules;
        public final List<String> covered;
        public final List<String> uncovered;

        RuleCoverage(String decision, List<String> rules, List<String> covered, List<String> uncovered) {
            this.decision = decision;
            this.rules = Collections.unmodifiableList(rules);
            this.covered = Collections.unmodifiableList(covered);
            this.uncovered = Collections.unmodifiableList(uncovered);
        }

        /** Covered rules as a share of all, from 0 to 1. */
        public double ratio() {
            return rules.isEmpty() ? 1.0 : (double) covered.size() / rules.size();
        }
    }

    // --- preparing a block -------------------------------------------------------------------------

    /** A block made ready to run: its chain cut, its decision parsed, its expectations assigned. */
    private static final class Block {
        final DmnEvaluator.DmnDecisionEvaluator decision;
        final Map<String, DmnEvaluator.DmnDecisionEvaluator> decisions;
        /** Values the running tables read that no column supplies; the runner gives them null. */
        final List<String> unsupplied;
        /** Each expected output to the decision that gives it. */
        final Map<String, String> givers;

        Block(DmnEvaluator.DmnDecisionEvaluator decision, Map<String, DmnEvaluator.DmnDecisionEvaluator> decisions,
              List<String> unsupplied, Map<String, String> givers) {
            this.decision = decision;
            this.decisions = decisions;
            this.unsupplied = unsupplied;
            this.givers = givers;
        }

        String nameOf(String decisionKey) {
            DmnEvaluator.DmnDecisionEvaluator giver = decisions.get(decisionKey);
            return giver == null ? decisionKey : giver.name();
        }
    }

    private Block prepare(DecisionTests block) {
        Block prepared = blocks.get(block);
        if (prepared == null) {
            prepared = prepareBlock(block);
            Block raced = blocks.putIfAbsent(block, prepared);
            prepared = raced != null ? raced : prepared;
        }
        return prepared;
    }

    private Block prepareBlock(DecisionTests block) {
        ChainScope scope = ChainScope.of(tables, block.decision, block.inputColumns);
        String xml = scope.cutXml(dmnXml);
        Map<String, DmnEvaluator.DmnDecisionEvaluator> decisions = parsed.get(xml);
        if (decisions == null) {
            decisions = evaluator.loadDecisionsFromString(xml);
            Map<String, DmnEvaluator.DmnDecisionEvaluator> raced = parsed.putIfAbsent(xml, decisions);
            decisions = raced != null ? raced : decisions;
        }
        DmnEvaluator.DmnDecisionEvaluator decision = decisions.get(block.decision);
        if (decision == null) {
            throw new DmnEvaluator.DmnDecisionNotFoundException(block.decision, "the DMN", decisions.keySet());
        }

        List<String> unsupplied = new ArrayList<String>();
        for (String variable : scope.needed) {
            if (!block.inputColumns.contains(variable)) {
                unsupplied.add(variable);
            }
        }

        // An output of the block's own decision is checked there, even when a table on the way gives
        // one of the same name; any other is checked against the decision on the way that gives it.
        DecisionTableReader.Table own = tables.get(block.decision);
        Map<String, String> givers = new HashMap<String, String>();
        for (String output : block.outputColumns) {
            String giver = own != null && gives(own, output) ? block.decision : scope.outputs.get(output);
            givers.put(output, giver != null ? giver : block.decision);
        }
        return new Block(decision, decisions, unsupplied, givers);
    }

    private static boolean gives(DecisionTableReader.Table table, String output) {
        for (DecisionTableReader.Column column : table.outputs) {
            if (output.equals(column.expression != null ? column.expression : column.id)) {
                return true;
            }
        }
        return false;
    }

    private Set<String> matchedIn(String decision) {
        Set<String> rules = matched.get(decision);
        if (rules == null) {
            rules = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
            Set<String> raced = matched.putIfAbsent(decision, rules);
            rules = raced != null ? raced : rules;
        }
        return rules;
    }

    // --- checking a result ------------------------------------------------------------------------

    /** What a table gave for one output: nothing, one value, or every matched rule's value in order. */
    private static Object valueOf(List<Map<String, Object>> results, String output) {
        List<Object> values = new ArrayList<Object>();
        for (Map<String, Object> entries : results) {
            // A one-output table answers under its own name, whatever the column calls it.
            values.add(entries.containsKey(output) || entries.size() != 1
                    ? entries.get(output) : entries.values().iterator().next());
        }
        if (values.isEmpty()) {
            return NO_MATCH;
        }
        return values.size() == 1 ? values.get(0) : values;
    }

    /** One expectation against what the table gave, failing in words: what was expected, what came. */
    private static void check(Object expected, Object actual, String output, String table) {
        if (actual == NO_MATCH) {
            if (expected == null) {
                return;
            }
            throw new AssertionError(output + ": expected " + shown(expected) + ", but no rule of " + table + " matched");
        }
        if (expected instanceof List && !(actual instanceof List)) {
            actual = Collections.singletonList(actual);
        }
        if (!(expected instanceof List) && actual instanceof List) {
            throw new AssertionError(output + ": expected " + shown(expected) + ", but " + ((List<?>) actual).size()
                    + " rules of " + table + " matched, giving " + shown(actual)
                    + " — expect them all as a list, like [A, B]");
        }
        if (!same(expected, actual)) {
            throw new AssertionError(output + ": expected " + shown(expected) + ", " + table + " gave " + shown(actual));
        }
    }

    /** Equal as test values: numbers by value whatever their type, lists and maps element by element. */
    static boolean same(Object expected, Object actual) {
        if (expected instanceof List && actual instanceof List) {
            List<?> e = (List<?>) expected;
            List<?> a = (List<?>) actual;
            if (e.size() != a.size()) {
                return false;
            }
            for (int i = 0; i < e.size(); i++) {
                if (!same(e.get(i), a.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (expected instanceof Map && actual instanceof Map) {
            Map<?, ?> e = (Map<?, ?>) expected;
            Map<?, ?> a = (Map<?, ?>) actual;
            if (!e.keySet().equals(a.keySet())) {
                return false;
            }
            for (Map.Entry<?, ?> entry : e.entrySet()) {
                if (!same(entry.getValue(), a.get(entry.getKey()))) {
                    return false;
                }
            }
            return true;
        }
        if (expected instanceof Number && actual instanceof Number) {
            try {
                return new BigDecimal(expected.toString()).compareTo(new BigDecimal(actual.toString())) == 0;
            } catch (NumberFormatException e) {
                // NaN or an infinity, which have no decimal form
                return Double.compare(((Number) expected).doubleValue(), ((Number) actual).doubleValue()) == 0;
            }
        }
        return expected == null ? actual == null : expected.equals(actual);
    }

    private static String shown(Object value) {
        if (value == null) {
            return "nothing";
        }
        if (value instanceof List) {
            StringBuilder sb = new StringBuilder("[");
            for (Object item : (List<?>) value) {
                sb.append(sb.length() > 1 ? ", " : "").append(item == null ? "nothing" : String.valueOf(item));
            }
            return sb.append(']').toString();
        }
        return String.valueOf(value);
    }
}
