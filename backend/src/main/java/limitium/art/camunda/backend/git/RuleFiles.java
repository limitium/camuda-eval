package limitium.art.camunda.backend.git;

/** What counts as a rule file, and the few readings of one that more than one class needs. */
final class RuleFiles {

    /** A table with nothing in it: what a domain is compared with when it is added or removed. */
    static final String EMPTY_DMN = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><definitions xmlns=\"https://www.omg.org/spec/DMN/20191111/MODEL/\" id=\"empty\" name=\"empty\" namespace=\"empty\"/>";

    private RuleFiles() {
    }

    /**
     * A domain's table ({@code dmn/<name>.dmn}) or its tests ({@code yaml/<name>.yaml}): the only files
     * a commit takes and the only ones that make a space unsaved. A hidden file — a placeholder, or a
     * write still in progress ({@code .x.dmn123.tmp}) — is never one.
     */
    static boolean isRuleFile(String path) {
        if (path == null) {
            return false;
        }
        String name = path.substring(path.lastIndexOf('/') + 1);
        if (name.startsWith(".")) {
            return false;
        }
        return (path.startsWith("dmn/") && path.endsWith(".dmn")) || (path.startsWith("yaml/") && path.endsWith(".yaml"));
    }

    /** How many test cases a spec holds; 0 for none or one that does not read. */
    static int cases(String yaml) {
        if (yaml == null || yaml.isBlank()) {
            return 0;
        }
        try {
            return limitium.art.camunda.evaluator.testspec.TestSpecReader.read(yaml).caseCount();
        } catch (RuntimeException e) {
            return 0;
        }
    }
}
