package limitium.art.camunda.evaluator.diff;

import java.util.Collections;
import java.util.List;

public class DecisionDiff {
    public final String id;
    public final String leftName;
    public final String rightName;
    public final ChangeType change;
    /** True when either side is not a decision table (a literal expression, say). Rules are then empty rather than an error. */
    public final boolean nonTabular;
    public final String leftHitPolicy;
    public final String rightHitPolicy;
    public final List<ColumnDiff> inputs;
    /** A table's result columns; for a decision that is not a table, the one result it gives. */
    public final List<ColumnDiff> outputs;
    public final List<RuleDiff> rules;
    /** A literal-expression decision's text on each side; null for a table or a side without the decision. */
    public final String leftExpression;
    public final String rightExpression;

    public DecisionDiff(String id, String leftName, String rightName, ChangeType change, boolean nonTabular,
                        String leftHitPolicy, String rightHitPolicy,
                        List<ColumnDiff> inputs, List<ColumnDiff> outputs, List<RuleDiff> rules) {
        this(id, leftName, rightName, change, nonTabular, leftHitPolicy, rightHitPolicy, inputs, outputs, rules,
                null, null);
    }

    public DecisionDiff(String id, String leftName, String rightName, ChangeType change, boolean nonTabular,
                        String leftHitPolicy, String rightHitPolicy,
                        List<ColumnDiff> inputs, List<ColumnDiff> outputs, List<RuleDiff> rules,
                        String leftExpression, String rightExpression) {
        this.id = id;
        this.leftName = leftName;
        this.rightName = rightName;
        this.change = change;
        this.nonTabular = nonTabular;
        this.leftHitPolicy = leftHitPolicy;
        this.rightHitPolicy = rightHitPolicy;
        this.inputs = Collections.unmodifiableList(inputs);
        this.outputs = Collections.unmodifiableList(outputs);
        this.rules = Collections.unmodifiableList(rules);
        this.leftExpression = leftExpression;
        this.rightExpression = rightExpression;
    }
}
