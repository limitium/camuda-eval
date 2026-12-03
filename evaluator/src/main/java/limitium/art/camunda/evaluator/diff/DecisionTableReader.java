package limitium.art.camunda.evaluator.diff;

import org.camunda.bpm.model.dmn.Dmn;
import org.camunda.bpm.model.dmn.DmnModelInstance;
import org.camunda.bpm.model.dmn.instance.Decision;
import org.camunda.bpm.model.dmn.instance.DecisionTable;
import org.camunda.bpm.model.dmn.instance.Input;
import org.camunda.bpm.model.dmn.instance.InformationRequirement;
import org.camunda.bpm.model.dmn.instance.InputEntry;
import org.camunda.bpm.model.dmn.instance.InputExpression;
import org.camunda.bpm.model.dmn.instance.LiteralExpression;
import org.camunda.bpm.model.dmn.instance.Output;
import org.camunda.bpm.model.dmn.instance.OutputEntry;
import org.camunda.bpm.model.dmn.instance.Variable;
import org.camunda.bpm.model.xml.ModelException;

import java.io.ByteArrayInputStream;
import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads decision tables out of DMN XML in a form a diff or a merge can work with.
 *
 * <p>Deliberately tolerant where {@code DmnEvaluator.loadAllRules} is not: a decision with no
 * decision table (a literal expression) and a decision table with no rules are both normal inputs
 * here, reported as {@code tabular == false} or an empty rule list rather than thrown as errors.
 * A diff of two documents must not fail because one of them contains an empty table.
 *
 * <p>An empty cell reads as {@code null}, the same as a rule that has no entry for a column at all;
 * code comparing two sides must tell "this side has no such column" apart from it by the column
 * lists, never by the cell value.
 */
public final class DecisionTableReader {

    private DecisionTableReader() {
    }

    public static final class Column {
        public final String id;
        public final String label;
        /** Input expression text for an input; the output variable name for an output. */
        public final String expression;
        public final String typeRef;

        Column(String id, String label, String expression, String typeRef) {
            this.id = id;
            this.label = label;
            this.expression = expression;
            this.typeRef = typeRef;
        }
    }

    public static final class Rule {
        public final String id;
        public final String description;
        /** Each cell's text, trimmed; null when the cell is empty. */
        public final List<String> inputEntries;
        /** Each cell's text, trimmed; null when the cell is empty (the rule gives no value there). */
        public final List<String> outputEntries;

        Rule(String id, String description, List<String> inputEntries, List<String> outputEntries) {
            this.id = id;
            this.description = description;
            this.inputEntries = Collections.unmodifiableList(inputEntries);
            this.outputEntries = Collections.unmodifiableList(outputEntries);
        }
    }

    public static final class Table {
        public final String decisionId;
        public final String decisionName;
        /** False when the decision holds no decision table, e.g. a literal expression. */
        public final boolean tabular;
        /**
         * Hit policy including aggregation, for reading and comparing: "UNIQUE", "RULE ORDER",
         * "COLLECT SUM". Null when not tabular. Never split it to write it back — a policy name can
         * itself contain a space; write {@link #policy} and {@link #aggregation}.
         */
        public final String hitPolicy;
        /** The hit policy alone, as the XML attribute holds it ("RULE ORDER", "COLLECT"). Null when not tabular. */
        public final String policy;
        /** The aggregation alone ("SUM", "COUNT", "MIN", "MAX"), or null when there is none. */
        public final String aggregation;
        public final List<Column> inputs;
        /** A table's result columns. Empty for a decision that is not a table: see {@link #variable}. */
        public final List<Column> outputs;
        public final List<Rule> rules;
        /** Ids of decisions this one consumes, from its information requirements. */
        public final List<String> requiredDecisions;
        /**
         * For a decision that is not a table, what it gives: its variable, read as a column whose
         * {@code expression} is the result name. Null for a table, or when the decision declares none.
         */
        public final Column variable;
        /** For a literal-expression decision, the expression text, trimmed. Null otherwise. */
        public final String expression;

        Table(String decisionId, String decisionName, boolean tabular, String policy, String aggregation,
              List<Column> inputs, List<Column> outputs, List<Rule> rules,
              List<String> requiredDecisions, Column variable, String expression) {
            this.decisionId = decisionId;
            this.decisionName = decisionName;
            this.tabular = tabular;
            this.policy = policy;
            this.aggregation = aggregation;
            this.hitPolicy = policy == null ? null : (aggregation == null ? policy : policy + " " + aggregation);
            this.inputs = Collections.unmodifiableList(inputs);
            this.outputs = Collections.unmodifiableList(outputs);
            this.rules = Collections.unmodifiableList(rules);
            this.requiredDecisions = Collections.unmodifiableList(requiredDecisions);
            this.variable = variable;
            this.expression = expression;
        }

        /** What this decision gives others: a table's result columns, or a literal's variable. */
        public List<Column> results() {
            if (tabular || variable == null) {
                return outputs;
            }
            return Collections.singletonList(variable);
        }
    }

    /** Reads every decision in the document, keyed by decision id, preserving document order. */
    public static Map<String, Table> read(String dmnXml) {
        DmnModelInstance model = parse(dmnXml);
        Map<String, Table> tables = new LinkedHashMap<String, Table>();
        for (Decision decision : model.getModelElementsByType(Decision.class)) {
            Table table = readDecision(decision);
            tables.put(table.decisionId, table);
        }
        return tables;
    }

    private static DmnModelInstance parse(String dmnXml) {
        try {
            return Dmn.readModelFromStream(new ByteArrayInputStream(dmnXml.getBytes("UTF-8")));
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8 unavailable", e);
        }
    }

    private static Table readDecision(Decision decision) {
        String id = decision.getId();
        String name = decision.getName();

        List<String> requiredDecisions = new ArrayList<String>();
        for (InformationRequirement requirement : decision.getInformationRequirements()) {
            Decision required;
            try {
                required = requirement.getRequiredDecision();
            } catch (ModelException e) {
                // Points at a decision that is not in this document — e.g. mid-merge, after one side
                // removed it. Nothing is required from a decision that does not exist.
                continue;
            }
            if (required != null && required.getId() != null) {
                requiredDecisions.add(required.getId());
            }
        }

        Collection<DecisionTable> decisionTables = decision.getChildElementsByType(DecisionTable.class);
        if (decisionTables.isEmpty()) {
            // Not a table: what it gives and, for a literal expression, its text are all there is to
            // compare. Without them an edited expression would read as unchanged.
            Variable variable = decision.getVariable();
            Collection<LiteralExpression> literals = decision.getChildElementsByType(LiteralExpression.class);
            LiteralExpression literal = literals.isEmpty() ? null : literals.iterator().next();
            String typeRef = variable == null ? null : variable.getTypeRef();
            if (typeRef == null && literal != null) {
                typeRef = literal.getTypeRef();
            }
            Column result = variable == null || variable.getName() == null
                    ? null
                    : new Column(variable.getId(), null, variable.getName(), typeRef);
            String text = literal == null || literal.getText() == null
                    ? null
                    : trimToNull(literal.getText().getTextContent());
            return new Table(id, name, false, null, null,
                    new ArrayList<Column>(), new ArrayList<Column>(), new ArrayList<Rule>(),
                    requiredDecisions, result, text);
        }

        DecisionTable table = decisionTables.iterator().next();

        List<Column> inputs = new ArrayList<Column>();
        for (Input input : table.getInputs()) {
            InputExpression expression = input.getInputExpression();
            String text = expression == null ? null : trimToNull(expression.getTextContent());
            String typeRef = expression == null ? null : expression.getTypeRef();
            inputs.add(new Column(input.getId(), input.getLabel(), text, typeRef));
        }

        List<Column> outputs = new ArrayList<Column>();
        for (Output output : table.getOutputs()) {
            // For an output the variable name is the stable identity, far more so than its generated id.
            outputs.add(new Column(output.getId(), output.getLabel(), output.getName(), output.getTypeRef()));
        }

        List<Rule> rules = new ArrayList<Rule>();
        for (org.camunda.bpm.model.dmn.instance.Rule rule : table.getRules()) {
            List<String> inputEntries = new ArrayList<String>();
            for (InputEntry entry : rule.getInputEntries()) {
                inputEntries.add(trimToNull(entry.getTextContent()));
            }
            List<String> outputEntries = new ArrayList<String>();
            for (OutputEntry entry : rule.getOutputEntries()) {
                outputEntries.add(trimToNull(entry.getTextContent()));
            }
            String description = rule.getDescription() == null
                    ? null
                    : trimToNull(rule.getDescription().getTextContent());
            rules.add(new Rule(rule.getId(), description, inputEntries, outputEntries));
        }

        // Kept apart: "RULE ORDER" is one policy, "COLLECT SUM" a policy and an aggregation.
        String policy = table.getHitPolicy() == null ? "UNIQUE" : table.getHitPolicy().toString();
        String aggregation = table.getAggregation() == null ? null : table.getAggregation().toString();
        return new Table(id, name, true, policy, aggregation, inputs, outputs, rules, requiredDecisions, null, null);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
