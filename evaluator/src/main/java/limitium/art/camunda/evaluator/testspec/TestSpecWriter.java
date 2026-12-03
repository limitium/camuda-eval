package limitium.art.camunda.evaluator.testspec;

import org.yaml.snakeyaml.nodes.NodeId;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.resolver.Resolver;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Emits the canonical form of a test spec, with columns padded so the rows line up.
 *
 * <p>Alignment by hand is tedious and decays; emitting it on every save means the file reads like a
 * table without anyone maintaining it. It also makes git diffs minimal — two people whose editors
 * disagree about quoting cannot manufacture a conflict — at the cost of any comments in the file.
 */
public final class TestSpecWriter {

    private static final String COLUMNS_PREFIX = "    columns: ";
    /**
     * Rows are indented so their opening bracket lands in the same column as the header's. YAML
     * allows any deeper indent for a sequence item, and lining them up is the entire point of a
     * columnar format: header and data should read as one table.
     */
    private static final String ROW_PREFIX = rowPrefix();
    /**
     * Full YAML 1.1 typing, stricter than {@link TestSpecReader}'s: text any YAML 1.1 reader would take
     * for another type is quoted, so the file means the same to the editor, which reads YAML 1.1, as
     * it does here.
     */
    private static final Resolver YAML_1_1 = new Resolver();

    private static String rowPrefix() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < COLUMNS_PREFIX.length() - 2; i++) {
            sb.append(' ');
        }
        return sb.append("- ").toString();
    }

    private TestSpecWriter() {
    }

    public static String write(TestSpec spec) {
        // A bare "tests:" parses to null, not to an empty list, and the editor's schema rejects it.
        // Canonical output must be something every consumer of the file accepts.
        if (spec.decisions.isEmpty()) {
            return "tests: []\n";
        }
        StringBuilder out = new StringBuilder();
        out.append("tests:\n");
        for (int d = 0; d < spec.decisions.size(); d++) {
            if (d > 0) {
                out.append('\n');
            }
            writeDecision(out, spec.decisions.get(d));
        }
        return out.toString();
    }

    private static void writeDecision(StringBuilder out, DecisionTests decision) {
        // Expectation headers are always quoted: "=>" is syntax in this format, and leaving it bare
        // invites an editor or a person to treat it as decoration and drop it.
        List<String> headers = new ArrayList<String>();
        headers.add(scalar(TestSpecReader.SCENARIO));
        for (String input : decision.inputColumns) {
            headers.add(scalar(input));
        }
        for (String output : decision.outputColumns) {
            headers.add(quote(TestSpecReader.EXPECT_PREFIX + " " + output));
        }

        List<List<String>> rows = new ArrayList<List<String>>();
        for (TestCase testCase : decision.cases) {
            List<String> cells = new ArrayList<String>();
            cells.add(scalar(testCase.scenario));
            for (int i = 0; i < decision.inputColumns.size(); i++) {
                cells.add(scalar(at(testCase.inputs, i)));
            }
            for (int i = 0; i < decision.outputColumns.size(); i++) {
                cells.add(scalar(at(testCase.expected, i)));
            }
            rows.add(cells);
        }

        int[] widths = new int[headers.size()];
        for (int c = 0; c < headers.size(); c++) {
            widths[c] = headers.get(c).length();
        }
        for (List<String> row : rows) {
            for (int c = 0; c < row.size() && c < widths.length; c++) {
                widths[c] = Math.max(widths[c], row.get(c).length());
            }
        }

        out.append("  - decision: ").append(scalar(decision.decision)).append('\n');
        out.append(COLUMNS_PREFIX).append(flow(headers, widths)).append('\n');
        if (rows.isEmpty()) {
            out.append("    rows: []\n");
            return;
        }
        out.append("    rows:\n");
        for (List<String> row : rows) {
            out.append(ROW_PREFIX).append(flow(row, widths)).append('\n');
        }
    }

    /**
     * A flow sequence whose cells start at the same offset on every row. Padding goes after the
     * separator, so commas sit against their value rather than floating in whitespace.
     */
    private static String flow(List<String> cells, int[] widths) {
        StringBuilder sb = new StringBuilder("[");
        for (int c = 0; c < cells.size(); c++) {
            String cell = cells.get(c);
            sb.append(cell);
            if (c == cells.size() - 1) {
                break;
            }
            sb.append(',');
            int width = c < widths.length ? widths[c] : cell.length();
            for (int pad = cell.length(); pad < width; pad++) {
                sb.append(' ');
            }
            sb.append(' ');
        }
        return sb.append(']').toString();
    }

    /** Renders one value, quoting only where YAML would otherwise read it as something else. */
    static String scalar(Object value) {
        if (value == null) {
            return "~";
        }
        if (value instanceof Double || value instanceof Float) {
            double number = ((Number) value).doubleValue();
            // Java spells these NaN and Infinity, which YAML reads as text.
            if (Double.isNaN(number)) {
                return ".nan";
            }
            if (Double.isInfinite(number)) {
                return number > 0 ? ".inf" : "-.inf";
            }
        }
        if (value instanceof Boolean || value instanceof Number) {
            return value.toString();
        }
        if (value instanceof Map) {
            StringBuilder sb = new StringBuilder("{");
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                sb.append(sb.length() > 1 ? ", " : "").append(scalar(entry.getKey()))
                        .append(": ").append(scalar(entry.getValue()));
            }
            return sb.append('}').toString();
        }
        if (value instanceof List) {
            List<?> list = (List<?>) value;
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(scalar(list.get(i)));
            }
            return sb.append(']').toString();
        }
        String text = value.toString();
        return needsQuoting(text) ? quote(text) : text;
    }

    private static boolean needsQuoting(String text) {
        if (text.isEmpty() || !text.trim().equals(text)) {
            return true;
        }
        // Text YAML would read as a number, a boolean, null, a date or a merge key, decided by YAML's
        // own rules rather than a copy of them: 0x1F, 1_000, .inf, NULL and 2024-01-15 included.
        if (YAML_1_1.resolve(NodeId.scalar, text, true) != Tag.STR) {
            return true;
        }
        // What flow syntax would cut in half, or read as a comment, an anchor, a tag or a block.
        if (text.indexOf(',') >= 0 || text.indexOf('[') >= 0 || text.indexOf(']') >= 0
                || text.indexOf('{') >= 0 || text.indexOf('}') >= 0 || text.indexOf('#') >= 0
                || text.indexOf(':') >= 0 || text.indexOf('"') >= 0 || text.indexOf('\'') >= 0) {
            return true;
        }
        char first = text.charAt(0);
        if (first == '-' || first == '?' || first == '&' || first == '*' || first == '!'
                || first == '>' || first == '|' || first == '%' || first == '@' || first == '`') {
            return true;
        }
        for (int i = 0; i < text.length(); i++) {
            if (isControl(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /** Line breaks, tabs and the like: only a double-quoted scalar can hold them unchanged. */
    private static boolean isControl(char c) {
        return c < 0x20 || c == 0x7F || c == 0x85 || c == 0x2028 || c == 0x2029 || c == 0xFEFF;
    }

    /** A double-quoted scalar: the one YAML style that can hold every character. */
    private static String quote(String text) {
        StringBuilder sb = new StringBuilder(text.length() + 2).append('"');
        for (int i = 0; i < text.length(); i++) {
            String escaped = escape(text.charAt(i));
            if (escaped != null) {
                sb.append(escaped);
            } else {
                sb.append(text.charAt(i));
            }
        }
        return sb.append('"').toString();
    }

    /**
     * How a double-quoted scalar has to write a character, or null when it can stand as it is. A raw
     * line break would be folded into a space on reading, and YAML refuses other control characters.
     */
    private static String escape(char c) {
        switch (c) {
            case '"': return "\\\"";
            case '\\': return "\\\\";
            case '\n': return "\\n";
            case '\r': return "\\r";
            case '\t': return "\\t";
            default:
                return isControl(c) ? String.format("\\u%04X", (int) c) : null;
        }
    }

    private static Object at(List<Object> values, int index) {
        return index < values.size() ? values.get(index) : null;
    }
}
