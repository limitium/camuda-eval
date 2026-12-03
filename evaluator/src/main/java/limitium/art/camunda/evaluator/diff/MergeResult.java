package limitium.art.camunda.evaluator.diff;

import java.util.Collections;
import java.util.List;

/**
 * The outcome of a three-way merge of one document: DMN from {@link DmnMerger}, YAML tests from
 * {@link TestSpecMerger}. Use {@link #merged()} and {@link #preview()} for the document; the
 * {@code mergedXml} and {@code previewXml} fields keep their names only for existing callers and for
 * the JSON the API already returns.
 */
public class MergeResult {
    public final boolean clean;
    /**
     * The merged document. Present whenever every conflict was resolved, null otherwise.
     *
     * @deprecated holds YAML too when the tests were merged; read {@link #merged()}. Kept under this
     * name because the API's JSON carries it.
     */
    @Deprecated
    public final String mergedXml;
    public final List<MergeConflict> conflicts;
    public final int cellsTakenFromTheirs;
    /** Rules in the result that the base did not have, added on either side; one added on both counts once. */
    public final int rulesAdded;
    /** Base rules the result no longer has, removed on either side. */
    public final int rulesRemoved;
    /**
     * The merged document with every open conflict answered "ours" for now: what the person resolving
     * looks at. Never landed — only {@link #merged()} is, and only when nothing is open.
     *
     * @deprecated holds YAML too when the tests were merged; read {@link #preview()}. Kept under this
     * name because the API's JSON carries it.
     */
    @Deprecated
    public final String previewXml;

    public MergeResult(boolean clean, String merged, List<MergeConflict> conflicts,
                       int cellsTakenFromTheirs, int rulesAdded, int rulesRemoved) {
        this(clean, merged, conflicts, cellsTakenFromTheirs, rulesAdded, rulesRemoved, merged);
    }

    public MergeResult(boolean clean, String merged, List<MergeConflict> conflicts,
                       int cellsTakenFromTheirs, int rulesAdded, int rulesRemoved, String preview) {
        this.previewXml = preview;
        this.clean = clean;
        this.mergedXml = merged;
        this.conflicts = Collections.unmodifiableList(conflicts);
        this.cellsTakenFromTheirs = cellsTakenFromTheirs;
        this.rulesAdded = rulesAdded;
        this.rulesRemoved = rulesRemoved;
    }

    /** The merged document (DMN or YAML), present whenever every conflict was resolved, null otherwise. */
    @SuppressWarnings("deprecation")
    public String merged() {
        return mergedXml;
    }

    /** The merged document with open conflicts read as "ours": what the person resolving looks at. */
    @SuppressWarnings("deprecation")
    public String preview() {
        return previewXml;
    }
}
