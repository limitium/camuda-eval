package limitium.art.camunda.evaluator.testspec;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestSpecTest {

    private static final String PRICING =
            "tests:\n"
            + "  - decision: Pricing\n"
            + "    columns: [scenario, amount, region, \"=> discount\"]\n"
            + "    rows:\n"
            + "      - [EU small order, 50,  EU, \"0%\"]\n"
            + "      - [EU bulk,        600, EU, \"10%\"]\n";

    @Test
    void readsColumnsAndRows() {
        TestSpec spec = TestSpecReader.read(PRICING);
        assertEquals(1, spec.decisions.size());

        DecisionTests decision = spec.decisions.get(0);
        assertEquals("Pricing", decision.decision);
        assertEquals(Arrays.asList("amount", "region"), decision.inputColumns);
        assertEquals(Arrays.asList("discount"), decision.outputColumns,
                "the => prefix marks an expectation and is not part of the output name");
        assertEquals(2, decision.cases.size());

        TestCase first = decision.cases.get(0);
        assertEquals("EU small order", first.scenario);
        assertEquals(Arrays.asList((Object) Integer.valueOf(50), "EU"), first.inputs);
        assertEquals(Arrays.asList((Object) "0%"), first.expected);
    }

    @Test
    @DisplayName("cells are values, not FEEL: 50 is a number and EU is a string")
    void cellsAreTypedValues() {
        Map<String, Object> inputs = TestSpecReader.read(PRICING)
                .decisions.get(0).cases.get(0)
                .inputsAsMap(Arrays.asList("amount", "region"));

        assertEquals(Integer.valueOf(50), inputs.get("amount"));
        assertEquals("EU", inputs.get("region"));
    }

    @Test
    @DisplayName("a block per decision, so tables with different inputs do not distort each other")
    void severalDecisionsEachKeepTheirOwnColumns() {
        String yaml = PRICING
                + "\n"
                + "  - decision: Fees\n"
                + "    columns: [scenario, amount, \"=> fee\", \"=> tier\"]\n"
                + "    rows:\n"
                + "      - [zero, 0, \"0\", basic]\n";

        TestSpec spec = TestSpecReader.read(yaml);
        assertEquals(2, spec.decisions.size());
        assertEquals(3, spec.caseCount());

        DecisionTests fees = spec.decisions.get(1);
        assertEquals(Arrays.asList("amount"), fees.inputColumns);
        assertEquals(Arrays.asList("fee", "tier"), fees.outputColumns,
                "several expected outputs per row, which the old one-value 'out' could not express");
        assertEquals(Arrays.asList((Object) "0", "basic"), fees.cases.get(0).expected);
    }

    @Test
    @DisplayName("a list cell carries a COLLECT decision's expected results")
    void listExpectation() {
        String yaml = "tests:\n"
                + "  - decision: MultiHit\n"
                + "    columns: [scenario, x, \"=> out\"]\n"
                + "    rows:\n"
                + "      - [collects in order, anything, [A, B]]\n";

        Object expected = TestSpecReader.read(yaml).decisions.get(0).cases.get(0).expected.get(0);
        assertEquals(Arrays.asList("A", "B"), expected);
    }

    // --- canonical output ------------------------------------------------------------------

    @Test
    @DisplayName("header and rows form one table: every cell starts in the same column")
    void writesAlignedColumns() {
        String written = TestSpecWriter.write(TestSpecReader.read(PRICING));

        List<Integer> bracketAt = new java.util.ArrayList<Integer>();
        List<Integer> secondCellAt = new java.util.ArrayList<Integer>();
        for (String line : written.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("columns: [") && !trimmed.startsWith("- [")) {
                continue;
            }
            bracketAt.add(Integer.valueOf(line.indexOf('[')));
            int cell = line.indexOf(',') + 1;
            while (cell < line.length() && line.charAt(cell) == ' ') {
                cell++;
            }
            secondCellAt.add(Integer.valueOf(cell));
        }

        assertEquals(3, bracketAt.size(), "one header and two rows:\n" + written);
        for (int i = 1; i < bracketAt.size(); i++) {
            assertEquals(bracketAt.get(0), bracketAt.get(i), "brackets align:\n" + written);
            assertEquals(secondCellAt.get(0), secondCellAt.get(i),
                    "second cell starts in the same column:\n" + written);
        }
        assertTrue(written.contains("\"=> discount\""), "the expectation header is quoted:\n" + written);
    }

    @Test
    void roundTripsWithoutDrift() {
        String once = TestSpecWriter.write(TestSpecReader.read(PRICING));
        String twice = TestSpecWriter.write(TestSpecReader.read(once));
        assertEquals(once, twice, "canonical output must be a fixed point");

        TestSpec reread = TestSpecReader.read(once);
        assertEquals(2, reread.decisions.get(0).cases.size());
        assertEquals(Integer.valueOf(600), reread.decisions.get(0).cases.get(1).inputs.get(0));
    }

    @Test
    @DisplayName("values that would parse as something else are quoted on the way out")
    void quotesAmbiguousValues() {
        String yaml = "tests:\n"
                + "  - decision: D\n"
                + "    columns: [scenario, flag, \"=> out\"]\n"
                + "    rows:\n"
                + "      - [\"looks boolean\", \"yes\", \"no\"]\n"
                + "      - [\"looks numeric\", \"007\", \"1.5\"]\n";

        String written = TestSpecWriter.write(TestSpecReader.read(yaml));
        assertTrue(written.contains("\"yes\""), "a string 'yes' must not become a boolean:\n" + written);
        assertTrue(written.contains("\"007\""), "a string '007' must not become a number:\n" + written);

        TestCase reread = TestSpecReader.read(written).decisions.get(0).cases.get(0);
        assertEquals("yes", reread.inputs.get(0));
        assertEquals("no", reread.expected.get(0));
    }

    /** A one-case spec whose inputs are the given values, written and read back. */
    private static List<Object> roundTrip(List<Object> values) {
        List<String> columns = new java.util.ArrayList<String>();
        for (int i = 0; i < values.size(); i++) {
            columns.add("c" + i);
        }
        TestSpec spec = new TestSpec(java.util.Collections.singletonList(new DecisionTests("D", columns,
                Arrays.asList("out"), java.util.Collections.singletonList(
                        new TestCase("case", values, Arrays.<Object>asList("x"))))));
        String written = TestSpecWriter.write(spec);
        List<Object> back = TestSpecReader.read(written).decisions.get(0).cases.get(0).inputs;
        assertEquals(written, TestSpecWriter.write(TestSpecReader.read(written)), "written twice, the same");
        return back;
    }

    @Test
    @DisplayName("text that YAML 1.1 would read as a date, a null, a number or a merge key stays text")
    void textThatLooksTypedRoundTripsAsText() {
        List<Object> values = Arrays.<Object>asList("2024-01-15", "2024-01-15T10:00:00Z", "NULL", "Null", "null", "~",
                "0x1F", "1_000", ".inf", "-.Inf", ".NaN", "0o17", "017", "1e3", "190:20:30", "<<", "=", "yes", "No", "OFF",
                "true", "False", "Infinity", "a\\b");
        assertEquals(values, roundTrip(values));
    }

    @Test
    @DisplayName("line breaks and other control characters survive, rather than being folded or refused")
    void controlCharactersRoundTrip() {
        List<Object> values = Arrays.<Object>asList("line1\nline2", "tab\there", "cr\rhere", "bell\u0007", "nel\u0085",
                "trailing ", " leading", "", "quote \"x\"", "it's");
        assertEquals(values, roundTrip(values));
    }

    @Test
    @DisplayName("typed values keep their type: numbers, booleans, null, infinities, lists and maps")
    void typedValuesRoundTrip() {
        java.util.Map<String, Object> context = new java.util.LinkedHashMap<String, Object>();
        context.put("age", 30);
        context.put("name", "Ana");
        List<Object> values = Arrays.<Object>asList(50, 1.5, true, false, null, Double.POSITIVE_INFINITY,
                Double.NEGATIVE_INFINITY, Arrays.<Object>asList("A", 1), context);
        assertEquals(values, roundTrip(values));
        List<Object> nan = roundTrip(Arrays.<Object>asList(Double.NaN));
        assertTrue(Double.isNaN((Double) nan.get(0)));
    }

    @Test
    @DisplayName("unquoted, only true and false are booleans: yes, no, on, off stay text, so NO is Norway")
    void onlyTrueAndFalseAreBooleans() {
        String yaml = "tests:\n"
                + "  - decision: D\n"
                + "    columns: [scenario, a, b, c, d, e, f, g, \"=> out\"]\n"
                + "    rows:\n"
                + "      - [case, NO, yes, on, Off, true, FALSE, 2024-01-15, x]\n";
        assertEquals(Arrays.<Object>asList("NO", "yes", "on", "Off", true, false, "2024-01-15"),
                TestSpecReader.read(yaml).decisions.get(0).cases.get(0).inputs);
    }

    @Test
    @DisplayName("an empty cell is passed as null, not left out: the engine refuses a missing variable")
    void emptyCellsArePassedAsNull() {
        String yaml = "tests:\n"
                + "  - decision: D\n"
                + "    columns: [scenario, a, b, \"=> out\"]\n"
                + "    rows:\n"
                + "      - [case, ~, 1, x]\n";
        Map<String, Object> inputs = TestSpecReader.read(yaml).decisions.get(0).cases.get(0)
                .inputsAsMap(Arrays.asList("a", "b"));
        assertTrue(inputs.containsKey("a"), inputs.toString());
        assertEquals(null, inputs.get("a"));
        assertEquals(Integer.valueOf(1), inputs.get("b"));
    }

    // --- errors name the place ---------------------------------------------------------------

    @Test
    void rowWithWrongCellCountIsRejectedByPosition() {
        String yaml = "tests:\n"
                + "  - decision: Pricing\n"
                + "    columns: [scenario, amount, \"=> discount\"]\n"
                + "    rows:\n"
                + "      - [ok, 1, \"0%\"]\n"
                + "      - [short, 2]\n";

        TestSpecReader.TestSpecException error = assertThrows(TestSpecReader.TestSpecException.class,
                new org.junit.jupiter.api.function.Executable() {
                    public void execute() {
                        TestSpecReader.read(yaml);
                    }
                });
        assertTrue(error.getMessage().contains("row 2"), error.getMessage());
        assertTrue(error.getMessage().contains("Pricing"), error.getMessage());
    }

    @Test
    void missingExpectationColumnIsRejected() {
        String yaml = "tests:\n"
                + "  - decision: Pricing\n"
                + "    columns: [scenario, amount]\n"
                + "    rows: []\n";

        TestSpecReader.TestSpecException error = assertThrows(TestSpecReader.TestSpecException.class,
                new org.junit.jupiter.api.function.Executable() {
                    public void execute() {
                        TestSpecReader.read(yaml);
                    }
                });
        assertTrue(error.getMessage().contains("=>"), "the message should show how to fix it: "
                + error.getMessage());
    }

    @Test
    void missingScenarioColumnIsRejected() {
        String yaml = "tests:\n"
                + "  - decision: Pricing\n"
                + "    columns: [amount, \"=> discount\"]\n"
                + "    rows: []\n";

        assertThrows(TestSpecReader.TestSpecException.class,
                new org.junit.jupiter.api.function.Executable() {
                    public void execute() {
                        TestSpecReader.read(yaml);
                    }
                });
    }

    @Test
    @DisplayName("an empty spec is written as an empty list, never a bare key that parses to null")
    void emptySpecCanonicalFormIsAnEmptyList() {
        String written = TestSpecWriter.write(TestSpecReader.read("tests:\n"));
        assertEquals("tests: []\n", written);
        assertEquals(0, TestSpecReader.read(written).decisions.size());
    }

    @Test
    void emptyFileIsNoTestsRatherThanAnError() {
        assertEquals(0, TestSpecReader.read("").decisions.size());
        assertEquals(0, TestSpecReader.read("tests:\n").decisions.size());
    }
}
