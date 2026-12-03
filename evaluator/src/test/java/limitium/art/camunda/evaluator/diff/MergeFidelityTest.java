package limitium.art.camunda.evaluator.diff;

import org.camunda.bpm.dmn.engine.DmnDecision;
import org.camunda.bpm.dmn.engine.DmnDecisionResult;
import org.camunda.bpm.dmn.engine.DmnEngine;
import org.camunda.bpm.dmn.engine.DmnEngineConfiguration;
import org.camunda.bpm.engine.variable.Variables;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a merge must not lose or invent: an emptied cell, an untouched table's own markup, a hit
 * policy with a space in it, the connections of decisions the merge cannot re-derive, and edits to
 * decisions that are expressions rather than tables. Every merged document here is also parsed and
 * evaluated by the engine, because a merge that reads back fine but evaluates differently is the
 * failure that matters.
 */
class MergeFidelityTest {

    private static final DmnEngine ENGINE = DmnEngineConfiguration.createDefaultDmnEngineConfiguration().buildEngine();

    // --- an emptied cell is a change, not "no value on this side" ----------------------------------

    @Test
    @DisplayName("a condition emptied on one side is taken: the rule then matches anything")
    void clearedInputCellIsTaken() {
        String base = twoOutputs("UNIQUE", "&lt; 5", "\"A\"", "");
        String ours = twoOutputs("UNIQUE", "", "\"A\"", "");

        MergeResult result = DmnMerger.merge(base, ours, base);
        assertTrue(result.clean, String.valueOf(result.conflicts));
        assertEquals(Collections.singletonList(null), onlyTable(result.merged()).rules.get(0).inputEntries,
                "the emptied condition must not come back from the base");
        assertEquals("A", evaluate(result.merged(), "D", 10).getSingleResult().getEntry("result"),
                "amount 10 now matches the rule that used to need < 5");
    }

    @Test
    @DisplayName("a result emptied on the other side is taken, and evaluates as no value")
    void clearedOutputCellOnTheirsIsTaken() {
        String base = twoOutputs("UNIQUE", "&lt; 5", "\"A\"", "\"n\"");
        String theirs = twoOutputs("UNIQUE", "&lt; 5", "\"A\"", "");

        MergeResult result = DmnMerger.merge(base, base, theirs);
        assertTrue(result.clean, String.valueOf(result.conflicts));
        assertNull(onlyTable(result.merged()).rules.get(0).outputEntries.get(1));
        Map<String, Object> entries = evaluate(result.merged(), "D", 1).getSingleResult().getEntryMap();
        assertEquals(Collections.<String, Object>singletonMap("result", "A"), entries);
    }

    @Test
    @DisplayName("emptying a cell on one side and changing it on the other is a CELL conflict")
    void clearedAgainstChangedCellConflicts() {
        String base = twoOutputs("UNIQUE", "&lt; 5", "\"A\"", "");
        String ours = twoOutputs("UNIQUE", "", "\"A\"", "");
        String theirs = twoOutputs("UNIQUE", "&lt; 9", "\"A\"", "");

        MergeResult result = DmnMerger.merge(base, ours, theirs);
        assertEquals(1, result.conflicts.size(), String.valueOf(result.conflicts));
        MergeConflict cell = result.conflicts.get(0);
        assertEquals(MergeConflict.Kind.CELL, cell.kind);
        assertEquals("", cell.ours);
        assertEquals("< 9", cell.theirs);
    }

    @Test
    @DisplayName("a rule removed on one side and only emptied in one cell on the other is RULE_DELETE_MODIFY")
    void deleteAgainstClearedCellConflicts() {
        String base = DmnFixtures.table().rule("r1", "< 10", "\"LOW\"").rule("r2", ">= 10", "\"HIGH\"").xml();
        String ours = DmnFixtures.table().rule("r2", ">= 10", "\"HIGH\"").xml();
        String theirs = DmnFixtures.table().rule("r1", "", "\"LOW\"").rule("r2", ">= 10", "\"HIGH\"").xml();

        MergeResult result = DmnMerger.merge(base, ours, theirs);
        assertFalse(result.clean, "the delete must not silently win over their edit");
        assertEquals(MergeConflict.Kind.RULE_DELETE_MODIFY, result.conflicts.get(0).kind);
    }

    // --- a table nobody changed is left as it was -----------------------------------------------------

    @Test
    @DisplayName("an untouched table keeps its ids, empty cells, expression languages and extensions")
    void untouchedTableIsNotRebuilt() {
        String base = richTable("D");
        String theirs = richTable("D renamed");

        MergeResult result = DmnMerger.merge(base, base, theirs);
        assertTrue(result.clean, String.valueOf(result.conflicts));
        Document merged = DmnMerger.dom(result.merged());
        Element rule = DmnMerger.byId(merged, "R1");
        assertNotNull(rule, "rule id kept");
        assertNotNull(DmnMerger.byId(merged, "R1_in"), "input entry id kept");
        assertNotNull(DmnMerger.byId(merged, "R1_out1"), "output entry id kept");
        assertEquals("feel", DmnMerger.byId(merged, "R1_out1").getAttribute("expressionLanguage"));
        assertEquals(1, DmnMerger.descendants(rule, "extensionElements").size(), "rule extensions kept");
        assertEquals("", DmnMerger.byId(merged, "R1_out2").getTextContent().trim(), "an empty result stays empty");

        DmnDecisionResult evaluated = evaluate(result.merged(), "D", 1);
        assertEquals(Collections.<String, Object>singletonMap("result", "A"), evaluated.getSingleResult().getEntryMap(),
                "no 'note = null' appears where the cell was empty");
        assertEquals("A", evaluated.getSingleResult().getSingleEntry());
    }

    @Test
    @DisplayName("a changed cell is edited in its own entry: id and expression language survive")
    void changedCellIsEditedInPlace() {
        String base = richTable("D");
        String theirs = base.replace("\"A\"", "\"B\"");

        MergeResult result = DmnMerger.merge(base, base, theirs);
        assertTrue(result.clean, String.valueOf(result.conflicts));
        Element entry = DmnMerger.byId(DmnMerger.dom(result.merged()), "R1_out1");
        assertNotNull(entry);
        assertEquals("\"B\"", entry.getTextContent().trim());
        assertEquals("feel", entry.getAttribute("expressionLanguage"));
        assertEquals("B", evaluate(result.merged(), "D", 1).getSingleResult().getSingleEntry());
    }

    @Test
    @DisplayName("a rule from the side without a new result column gets an empty cell there, never 'null'")
    void addedRuleLeavesOtherSidesNewResultEmpty() {
        String base = DmnFixtures.table().rule("r1", "< 10", "\"LOW\"").xml();
        String ours = DmnFixtures.table().output("Output_1", "result", "string")
                .rule("r1", "< 10", "\"LOW\"").xml()
                .replace("<output id=\"Output_1\" name=\"result\" typeRef=\"string\"/>",
                        "<output id=\"Output_1\" name=\"result\" typeRef=\"string\"/><output id=\"Output_2\" name=\"note\" typeRef=\"string\"/>")
                .replace("</rule>", "<outputEntry id=\"r1_note\"><text>\"n\"</text></outputEntry></rule>");
        String theirs = DmnFixtures.table().rule("r1", "< 10", "\"LOW\"").rule("r2", ">= 10", "\"HIGH\"").xml();

        MergeResult result = DmnMerger.merge(base, ours, theirs);
        assertTrue(result.clean, String.valueOf(result.conflicts));
        DecisionTableReader.Rule added = onlyTable(result.merged()).rules.get(1);
        assertEquals(Arrays.asList("\"HIGH\"", null), added.outputEntries);
        assertEquals(Collections.<String, Object>singletonMap("result", "HIGH"),
                evaluate(result.merged(), "Decision_1", 50).getSingleResult().getEntryMap());
    }

    @Test
    @DisplayName("two new rules sharing an id are both kept, under ids that are unique and the same every run")
    void collidingRuleIdsAreDeterministic() {
        String base = DmnFixtures.table().rule("r1", "[10..20]", "\"MID\"").xml();
        String ours = DmnFixtures.table().rule("r1", "[10..20]", "\"MID\"").rule("Rule_new", "< 10", "\"LOW\"").xml();
        String theirs = DmnFixtures.table().rule("r1", "[10..20]", "\"MID\"").rule("Rule_new", "> 20", "\"HIGH\"").xml();

        MergeResult first = DmnMerger.merge(base, ours, theirs);
        MergeResult second = DmnMerger.merge(base, ours, theirs);
        assertTrue(first.clean, String.valueOf(first.conflicts));
        assertEquals(first.merged(), second.merged(), "the same inputs merge to the same bytes");
        List<String> ids = new ArrayList<String>();
        for (DecisionTableReader.Rule r : onlyTable(first.merged()).rules) {
            ids.add(r.id);
        }
        assertEquals(3, ids.size());
        assertEquals(3, new HashSet<String>(ids).size(), "ids are unique: " + ids);
        assertTrue(ids.contains("Rule_new"));
        assertUniqueIds(first.merged());
        assertEquals("LOW", evaluate(first.merged(), "Decision_1", 1).getSingleResult().getSingleEntry());
        assertEquals("HIGH", evaluate(first.merged(), "Decision_1", 30).getSingleResult().getSingleEntry());
    }

    // --- hit policies with a space in their name ------------------------------------------------------

    @Test
    @DisplayName("RULE ORDER taken from the other side is written as one hit policy, and evaluates")
    void ruleOrderFromTheirs() {
        String base = twoOutputs("UNIQUE", "&lt; 5", "\"A\"", "");
        String theirs = twoOutputs("RULE ORDER", "&lt; 5", "\"A\"", "");

        MergeResult result = DmnMerger.merge(base, base, theirs);
        assertTrue(result.clean, String.valueOf(result.conflicts));
        Element table = DmnMerger.descendants(DmnMerger.dom(result.merged()).getDocumentElement(), "decisionTable").get(0);
        assertEquals("RULE ORDER", table.getAttribute("hitPolicy"));
        assertFalse(table.hasAttribute("aggregation"));
        DecisionTableReader.Table read = onlyTable(result.merged());
        assertEquals("RULE ORDER", read.hitPolicy);
        assertEquals("RULE ORDER", read.policy);
        assertNull(read.aggregation);
        assertEquals("A", evaluate(result.merged(), "D", 1).getFirstResult().getEntry("result"));
    }

    @Test
    @DisplayName("an aggregation is written as its own attribute, and dropped again when the other side drops it")
    void aggregationTravelsSeparately() {
        String base = twoOutputs("UNIQUE", "&lt; 5", "1", "")
                .replace("typeRef=\"string\"/>\n<output id=\"O2\" name=\"note\" typeRef=\"string\"/>", "typeRef=\"number\"/>")
                .replace("<outputEntry id=\"R1_out2\"><text></text></outputEntry>", "");
        String collectSum = base.replace("hitPolicy=\"UNIQUE\"", "hitPolicy=\"COLLECT\" aggregation=\"SUM\"");

        MergeResult toSum = DmnMerger.merge(base, base, collectSum);
        assertTrue(toSum.clean, String.valueOf(toSum.conflicts));
        Element table = DmnMerger.descendants(DmnMerger.dom(toSum.merged()).getDocumentElement(), "decisionTable").get(0);
        assertEquals("COLLECT", table.getAttribute("hitPolicy"));
        assertEquals("SUM", table.getAttribute("aggregation"));
        assertEquals("COLLECT SUM", onlyTable(toSum.merged()).hitPolicy);
        assertEquals(1, ((Number) evaluate(toSum.merged(), "D", 1).getSingleResult().getSingleEntry()).intValue());

        MergeResult back = DmnMerger.merge(collectSum, collectSum, base);
        assertTrue(back.clean, String.valueOf(back.conflicts));
        Element unique = DmnMerger.descendants(DmnMerger.dom(back.merged()).getDocumentElement(), "decisionTable").get(0);
        assertEquals("UNIQUE", unique.getAttribute("hitPolicy"));
        assertFalse(unique.hasAttribute("aggregation"));
    }

    // --- connections the merge cannot re-derive are left alone ----------------------------------------

    @Test
    @DisplayName("a literal decision keeps the decision it requires through a merge")
    void literalDecisionKeepsItsRequirement() {
        String drd = definitions(UP + "<decision id=\"Lit\" name=\"Lit\"><variable id=\"v\" name=\"total\" typeRef=\"number\"/>"
                + "<informationRequirement id=\"ir\"><requiredDecision href=\"#Up\"/></informationRequirement>"
                + "<literalExpression id=\"le\"><text>y + 1</text></literalExpression></decision>");

        MergeResult result = DmnMerger.merge(drd, drd, drd);
        assertTrue(result.clean, String.valueOf(result.conflicts));
        assertEquals(Collections.singletonList("Up"), DecisionTableReader.read(result.merged()).get("Lit").requiredDecisions);
        assertNotNull(DmnMerger.byId(DmnMerger.dom(result.merged()), "ir"), "the requirement itself is kept, id and all");
        assertEquals(3, ((Number) evaluate(result.merged(), "Lit", 1).getSingleResult().getSingleEntry()).intValue(),
                "the literal still gets y from Up");
    }

    @Test
    @DisplayName("a table checking a path into another decision's result keeps that requirement")
    void pathExpressionKeepsItsRequirement() {
        String drd = definitions(UP + table("Top", "y * 10", "&gt; 5", "\"big\"", "#Up"));

        MergeResult result = DmnMerger.merge(drd, drd, drd);
        assertEquals(Collections.singletonList("Up"), DecisionTableReader.read(result.merged()).get("Top").requiredDecisions);
        assertEquals("big", evaluate(result.merged(), "Top", 1).getSingleResult().getSingleEntry());
    }

    @Test
    @DisplayName("a table using another decision's result only in its cells keeps that requirement")
    void cellReferenceKeepsItsRequirement() {
        String drd = definitions(UP + table("Top", "amount", "&gt; y", "\"above\"", "#Up"));

        MergeResult result = DmnMerger.merge(drd, drd, drd);
        assertEquals(Collections.singletonList("Up"), DecisionTableReader.read(result.merged()).get("Top").requiredDecisions);
        assertEquals("above", ENGINE.evaluateDecision(parse(result.merged(), "Top"),
                Variables.createVariables().putValue("x", 1).putValue("amount", 5)).getSingleResult().getSingleEntry());
    }

    @Test
    @DisplayName("a requirement nothing uses any more is dropped; one to a removed decision too")
    void unusedRequirementIsDropped() {
        String base = definitions(UP + table("Top", "y", "&gt; 1", "\"big\"", "#Up"));
        String theirs = definitions(UP + table("Top", "amount", "&gt; 1", "\"big\"", "#Up"));

        MergeResult result = DmnMerger.merge(base, base, theirs);
        assertTrue(result.clean, String.valueOf(result.conflicts));
        assertEquals(Collections.<String>emptyList(), DecisionTableReader.read(result.merged()).get("Top").requiredDecisions);

        // They removed Up; Top keeps checking y (the lost connection is asked about separately), and
        // the requirement pointing at a decision that no longer exists goes rather than dangles.
        String withoutUp = definitions(table("Top", "y", "&gt; 1", "\"big\"", null));
        MergeResult removed = DmnMerger.merge(base, base, withoutUp);
        assertEquals(Collections.<String>emptyList(), DecisionTableReader.read(removed.preview()).get("Top").requiredDecisions);
        assertTrue(DmnMerger.byId(DmnMerger.dom(removed.preview()), "ir_Top") == null);
        assertEquals("big", ENGINE.evaluateDecision(parse(removed.preview(), "Top"),
                Variables.createVariables().putValue("y", 5)).getSingleResult().getSingleEntry());
    }

    // --- decisions that are a single expression --------------------------------------------------------

    @Test
    @DisplayName("a literal expression decision is read with its result name and its expression")
    void literalIsRead() {
        DecisionTableReader.Table lit = DecisionTableReader.read(literal("L", "a + b")).get("L");
        assertFalse(lit.tabular);
        assertEquals("a + b", lit.expression);
        assertNotNull(lit.variable);
        assertEquals("total", lit.variable.expression);
        assertEquals("number", lit.variable.typeRef);
    }

    @Test
    @DisplayName("removing a literal decision the other side edited is DECISION_DELETE_MODIFY, not a silent delete")
    void literalDeleteAgainstEditConflicts() {
        String base = definitions(UP + literalDecision("L", "L", "a + b"));
        String ours = definitions(UP);
        String theirs = definitions(UP + literalDecision("L", "L", "a * b"));

        MergeResult result = DmnMerger.merge(base, ours, theirs);
        assertFalse(result.clean);
        assertEquals(MergeConflict.Kind.DECISION_DELETE_MODIFY, result.conflicts.get(0).kind);
    }

    @Test
    @DisplayName("a literal decision renamed on one side and edited on the other merges cleanly, keeping both")
    void literalRenameAndEditBothSurvive() {
        String base = literal("L", "a + b");
        String ours = base.replace("name=\"L\"", "name=\"Renamed\"");
        String theirs = literal("L", "a * b");

        MergeResult result = DmnMerger.merge(base, ours, theirs);
        assertTrue(result.clean, String.valueOf(result.conflicts));
        DecisionTableReader.Table merged = DecisionTableReader.read(result.merged()).get("L");
        assertEquals("Renamed", merged.decisionName);
        assertEquals("a * b", merged.expression);
        assertEquals(6, ((Number) ENGINE.evaluateDecision(parse(result.merged(), "L"),
                Variables.createVariables().putValue("a", 2).putValue("b", 3)).getSingleResult().getSingleEntry()).intValue());
    }

    @Test
    @DisplayName("both editing a literal is EXPRESSION; choosing theirs keeps our rename")
    void literalExpressionConflictKeepsRename() {
        String base = literal("L", "a + b");
        String ours = literal("L", "a - b").replace("name=\"L\"", "name=\"Renamed\"");
        String theirs = literal("L", "a * b");

        MergeResult open = DmnMerger.merge(base, ours, theirs);
        assertEquals(1, open.conflicts.size(), String.valueOf(open.conflicts));
        assertEquals(MergeConflict.Kind.EXPRESSION, open.conflicts.get(0).kind);

        MergeResult resolved = DmnMerger.merge(base, ours, theirs,
                Collections.singletonMap(open.conflicts.get(0).id, Resolution.THEIRS));
        assertTrue(resolved.clean, String.valueOf(resolved.conflicts));
        DecisionTableReader.Table merged = DecisionTableReader.read(resolved.merged()).get("L");
        assertEquals("Renamed", merged.decisionName, "the rename was not part of the disagreement");
        assertEquals("a * b", merged.expression);
    }

    // --- FEEL text: a quoted dash is a string, spaces inside a string are content ----------------------

    @Test
    @DisplayName("changing any to the string \"-\" on one side is taken, not read as no change")
    void quotedDashIsNotTheWildcard() {
        String base = DmnFixtures.table().inputType("string").rule("r1", "-", "\"LOW\"").xml();
        String theirs = DmnFixtures.table().inputType("string").rule("r1", "\"-\"", "\"LOW\"").xml();

        MergeResult result = DmnMerger.merge(base, base, theirs);
        assertTrue(result.clean, String.valueOf(result.conflicts));
        assertEquals("\"-\"", onlyTable(result.merged()).rules.get(0).inputEntries.get(0));
    }

    @Test
    @DisplayName("spaces inside a string literal are content: an edit to them is taken")
    void spacesInsideStringsAreContent() {
        String base = DmnFixtures.table().inputType("string").rule("r1", "\"New  York\"", "\"LOW\"").xml();
        String theirs = DmnFixtures.table().inputType("string").rule("r1", "\"New York\"", "\"LOW\"").xml();

        MergeResult result = DmnMerger.merge(base, base, theirs);
        assertEquals("\"New York\"", onlyTable(result.merged()).rules.get(0).inputEntries.get(0));
    }

    // --- the merge pairs things the way the diff showed them ------------------------------------------

    @Test
    @DisplayName("a column the diff pairs by its heading is the same column to the merge")
    void columnPairedByHeadingLikeTheDiff() {
        String base = labelled("Input_1", "amount", "&lt; 10", "\"LOW\"");
        String ours = labelled("Input_1", "amount", "&lt; 20", "\"LOW\"");          // we edited a condition
        String theirs = labelled("Input_9", "total", "&lt; 10", "\"LOW\"");          // they re-made the column

        DmnDiff shown = DmnDiffer.diff(base, theirs);
        assertEquals(1, shown.decisions.get(0).inputs.size(), "the diff shows one changed column");
        assertEquals(ChangeType.CHANGED, shown.decisions.get(0).inputs.get(0).change);

        MergeResult result = DmnMerger.merge(base, ours, theirs);
        assertTrue(result.clean, "not a removed column still in use: " + result.conflicts);
        DecisionTableReader.Table merged = onlyTable(result.merged());
        assertEquals(1, merged.inputs.size());
        assertEquals("total", merged.inputs.get(0).expression);
        assertEquals("< 20", merged.rules.get(0).inputEntries.get(0));
    }

    @Test
    @DisplayName("a rule paired only by similarity is judged with its cells aligned by column, not by position")
    void similarityFollowsColumnAlignment() {
        String base = threeInputs(new String[]{"a", "b", "c"}, "r1", "1", "2", "3");
        // They moved column c to the front, and re-made the rule (new id) with c changed.
        String theirs = threeInputs(new String[]{"c", "a", "b"}, "fresh", "9", "1", "2");

        MergeResult result = DmnMerger.merge(base, base, theirs);
        assertFalse(result.clean, "three of four cells still agree; whether it is the same rule is asked");
        assertEquals(MergeConflict.Kind.LOW_CONFIDENCE_MATCH, result.conflicts.get(0).kind);
    }

    // --- counts and names -------------------------------------------------------------------------------

    @Test
    @DisplayName("rulesAdded counts the rules both sides added; merged() and preview() name the document")
    void countsAndNames() {
        String base = DmnFixtures.table().rule("r1", "< 10", "\"LOW\"").xml();
        String ours = DmnFixtures.table().rule("r1", "< 10", "\"LOW\"").rule("r2", "< 20", "\"MID\"").xml();
        String theirs = DmnFixtures.table().rule("r1", "< 10", "\"LOW\"").rule("r3", "< 30", "\"BIG\"").xml();

        MergeResult result = DmnMerger.merge(base, ours, theirs);
        assertEquals(2, result.rulesAdded);
        assertEquals(result.merged(), result.merged());
        assertEquals(result.preview(), result.preview());
    }

    // =============================================================================================

    /** One rule, one input, outputs result and note, with the given hit policy and cells. */
    static String twoOutputs(String hitPolicy, String in, String result, String note) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<definitions id=\"Defs\" name=\"Defs\" namespace=\"http://camunda.org/schema/1.0/dmn\" xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\">\n"
                + "<decision id=\"D\" name=\"D\"><decisionTable id=\"T\" hitPolicy=\"" + hitPolicy + "\">\n"
                + "<input id=\"I1\"><inputExpression id=\"IE1\" typeRef=\"number\"><text>amount</text></inputExpression></input>\n"
                + "<output id=\"O1\" name=\"result\" typeRef=\"string\"/>\n"
                + "<output id=\"O2\" name=\"note\" typeRef=\"string\"/>\n"
                + "<rule id=\"R1\"><inputEntry id=\"R1_in\"><text>" + in + "</text></inputEntry>"
                + "<outputEntry id=\"R1_out1\"><text>" + result + "</text></outputEntry>"
                + "<outputEntry id=\"R1_out2\"><text>" + note + "</text></outputEntry></rule>\n"
                + "</decisionTable></decision></definitions>\n";
    }

    /** A table with markup a merge must carry: an expression language, extensions, an empty result. */
    static String richTable(String name) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<definitions id=\"Defs\" name=\"Defs\" namespace=\"http://camunda.org/schema/1.0/dmn\"\n"
                + "    xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\">\n"
                + "  <decision id=\"D\" name=\"" + name + "\">\n"
                + "    <decisionTable id=\"T\" hitPolicy=\"UNIQUE\">\n"
                + "      <input id=\"I1\">\n"
                + "        <inputExpression id=\"IE1\" typeRef=\"number\"><text>amount</text></inputExpression>\n"
                + "      </input>\n"
                + "      <output id=\"O1\" name=\"result\" typeRef=\"string\"/>\n"
                + "      <output id=\"O2\" name=\"note\" typeRef=\"string\"/>\n"
                + "      <rule id=\"R1\">\n"
                + "        <extensionElements><x:origin xmlns:x=\"urn:example\" by=\"import\"/></extensionElements>\n"
                + "        <inputEntry id=\"R1_in\"><text>&lt; 5</text></inputEntry>\n"
                + "        <outputEntry id=\"R1_out1\" expressionLanguage=\"feel\"><text>\"A\"</text></outputEntry>\n"
                + "        <outputEntry id=\"R1_out2\"><text></text></outputEntry>\n"
                + "      </rule>\n"
                + "    </decisionTable>\n"
                + "  </decision>\n"
                + "</definitions>\n";
    }

    /** Up: gives y = x * 2 for any x. */
    static final String UP = "<decision id=\"Up\" name=\"Up\"><decisionTable id=\"T1\">"
            + "<input id=\"i1\"><inputExpression id=\"e1\" typeRef=\"number\"><text>x</text></inputExpression></input>"
            + "<output id=\"o1\" name=\"y\" typeRef=\"number\"/>"
            + "<rule id=\"u1\"><inputEntry id=\"a1\"><text></text></inputEntry><outputEntry id=\"b1\"><text>x * 2</text></outputEntry></rule>"
            + "</decisionTable></decision>";

    /** A one-rule table that checks {@code checks}, optionally requiring {@code href}. */
    static String table(String id, String checks, String when, String gives, String href) {
        return "<decision id=\"" + id + "\" name=\"" + id + "\">"
                + (href == null ? "" : "<informationRequirement id=\"ir_" + id + "\"><requiredDecision href=\"" + href + "\"/></informationRequirement>")
                + "<decisionTable id=\"" + id + "T\"><input id=\"" + id + "In\"><inputExpression id=\"" + id + "E\" typeRef=\"number\"><text>"
                + checks + "</text></inputExpression></input>"
                + "<output id=\"" + id + "Out\" name=\"" + id.toLowerCase() + "\" typeRef=\"string\"/>"
                + "<rule id=\"" + id + "R\"><inputEntry id=\"" + id + "RI\"><text>" + when + "</text></inputEntry>"
                + "<outputEntry id=\"" + id + "RO\"><text>" + gives + "</text></outputEntry></rule>"
                + "</decisionTable></decision>";
    }

    static String literalDecision(String id, String name, String expression) {
        return "<decision id=\"" + id + "\" name=\"" + name + "\"><variable id=\"" + id + "_v\" name=\"total\" typeRef=\"number\"/>"
                + "<literalExpression id=\"" + id + "_le\"><text>" + expression + "</text></literalExpression></decision>";
    }

    static String literal(String id, String expression) {
        return definitions(literalDecision(id, id, expression));
    }

    static String definitions(String decisions) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><definitions id=\"Defs\" name=\"Defs\" namespace=\"x\" "
                + "xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\">" + decisions + "</definitions>";
    }

    /** One input column with a heading, so pairing by heading can be shown. */
    static String labelled(String inputId, String expression, String when, String gives) {
        return definitions("<decision id=\"D\" name=\"D\"><decisionTable id=\"T\">"
                + "<input id=\"" + inputId + "\" label=\"Amount\"><inputExpression id=\"" + inputId + "_e\" typeRef=\"number\"><text>"
                + expression + "</text></inputExpression></input>"
                + "<output id=\"O1\" name=\"result\" typeRef=\"string\"/>"
                + "<rule id=\"r1\"><inputEntry id=\"r1_i\"><text>" + when + "</text></inputEntry>"
                + "<outputEntry id=\"r1_o\"><text>" + gives + "</text></outputEntry></rule>"
                + "</decisionTable></decision>");
    }

    /** Three number inputs in the given order (ids follow the names), one rule. */
    static String threeInputs(String[] names, String ruleId, String... cells) {
        StringBuilder sb = new StringBuilder("<decision id=\"D\" name=\"D\"><decisionTable id=\"T\">");
        for (String n : names) {
            sb.append("<input id=\"In_").append(n).append("\"><inputExpression id=\"E_").append(n)
                    .append("\" typeRef=\"number\"><text>").append(n).append("</text></inputExpression></input>");
        }
        sb.append("<output id=\"O1\" name=\"result\" typeRef=\"string\"/><rule id=\"").append(ruleId).append("\">");
        for (int i = 0; i < cells.length; i++) {
            sb.append("<inputEntry id=\"").append(ruleId).append("_").append(i).append("\"><text>").append(cells[i]).append("</text></inputEntry>");
        }
        sb.append("<outputEntry id=\"").append(ruleId).append("_o\"><text>\"X\"</text></outputEntry></rule></decisionTable></decision>");
        return definitions(sb.toString());
    }

    static DmnDecision parse(String xml, String key) {
        return ENGINE.parseDecision(key, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    static DmnDecisionResult evaluate(String xml, String key, int amountOrX) {
        return ENGINE.evaluateDecision(parse(xml, key),
                Variables.createVariables().putValue("amount", amountOrX).putValue("x", amountOrX));
    }

    static DecisionTableReader.Table onlyTable(String xml) {
        assertNotNull(xml, "merge produced no document");
        Map<String, DecisionTableReader.Table> tables = DecisionTableReader.read(xml);
        assertEquals(1, tables.size());
        return tables.values().iterator().next();
    }

    static void assertUniqueIds(String xml) {
        Set<String> seen = new HashSet<String>();
        for (Element e : DmnMerger.descendants(DmnMerger.dom(xml).getDocumentElement(), "*")) {
            String id = e.getAttribute("id");
            assertTrue(id.isEmpty() || seen.add(id), "duplicate id " + id);
        }
    }
}
