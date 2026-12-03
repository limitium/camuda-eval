package limitium.art.camunda.evaluator;

import org.camunda.bpm.dmn.engine.DmnDecision;
import org.camunda.bpm.dmn.engine.DmnDecisionResult;
import org.camunda.bpm.dmn.engine.DmnEngine;
import org.camunda.bpm.dmn.engine.delegate.DmnDecisionEvaluationEvent;
import org.camunda.bpm.dmn.engine.delegate.DmnDecisionEvaluationListener;
import org.camunda.bpm.dmn.engine.delegate.DmnDecisionTableEvaluationEvent;
import org.camunda.bpm.dmn.engine.delegate.DmnEvaluatedDecisionRule;
import org.camunda.bpm.dmn.engine.impl.DefaultDmnEngineConfiguration;
import org.camunda.bpm.dmn.engine.impl.hitpolicy.DefaultHitPolicyHandlerRegistry;
import org.camunda.bpm.dmn.engine.impl.hitpolicy.DmnHitPolicyException;
import org.camunda.bpm.dmn.engine.impl.hitpolicy.HitPolicyEntry;
import org.camunda.bpm.dmn.engine.impl.spi.hitpolicy.DmnHitPolicyHandler;
import org.camunda.bpm.dmn.engine.impl.spi.hitpolicy.DmnHitPolicyHandlerRegistry;
import org.camunda.bpm.engine.variable.VariableMap;
import org.camunda.bpm.engine.variable.Variables;
import org.camunda.bpm.model.dmn.BuiltinAggregator;
import org.camunda.bpm.model.dmn.Dmn;
import org.camunda.bpm.model.dmn.DmnModelInstance;
import org.camunda.bpm.model.dmn.HitPolicy;
import org.camunda.bpm.model.dmn.instance.Decision;
import org.camunda.bpm.model.dmn.instance.DecisionTable;
import org.camunda.bpm.model.dmn.instance.InputEntry;
import org.camunda.bpm.model.dmn.instance.OutputEntry;
import org.camunda.bpm.model.dmn.instance.Rule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Evaluates DMN decisions with Camunda's engine, FEEL only (see {@link DmnSafety}).
 *
 * <p>Thread-safe: one instance, and so one engine, can serve every caller at once. Everything an
 * evaluation did comes back with its result in an {@link Evaluation}; nothing accumulates here.
 */
public class DmnEvaluator {

    private static final Logger LOGGER = LoggerFactory.getLogger(DmnEvaluator.class);
    /** How a parsed source is named in messages when it did not come from a file. */
    private static final String GIVEN_DMN = "the given DMN";

    private final DmnEngine engine;
    private final EvaluationHandOver handOver = new EvaluationHandOver();

    /**
     * The engine reports an evaluation to listeners, not to the caller. The report is handed to the
     * thread that asked, which takes it right after the call: listeners run on that same thread.
     */
    private static final class EvaluationHandOver implements DmnDecisionEvaluationListener {
        private final ThreadLocal<DmnDecisionEvaluationEvent> event = new ThreadLocal<DmnDecisionEvaluationEvent>();

        @Override
        public void notify(DmnDecisionEvaluationEvent evaluation) {
            event.set(evaluation);
        }
    }

    public DmnEvaluator() {
        DefaultDmnEngineConfiguration configuration = DmnSafety.feelOnly(
                (DefaultDmnEngineConfiguration) DefaultDmnEngineConfiguration.createDefaultDmnEngineConfiguration());
        configuration.setCustomPostDecisionEvaluationListeners(
                Collections.<DmnDecisionEvaluationListener>singletonList(handOver));
        configuration.getTransformer().setHitPolicyHandlerRegistry(new NamingHitPolicies());
        engine = configuration.buildEngine();
    }

    /** One decision, ready to evaluate any number of times, from any thread. */
    public static final class DmnDecisionEvaluator {
        private final DmnDecision decision;
        private final DmnEvaluator evaluator;

        DmnDecisionEvaluator(DmnDecision decision, DmnEvaluator evaluator) {
            this.decision = decision;
            this.evaluator = evaluator;
        }

        /** The decision's id. */
        public String key() {
            return decision.getKey();
        }

        /** The decision's name as its table shows it, or its id when it has none. */
        public String name() {
            return decision.getName() != null && !decision.getName().trim().isEmpty() ? decision.getName() : decision.getKey();
        }

        /**
         * Evaluates the decision and every decision it requires.
         *
         * <p>A variable present with a null value is a value, FEEL's null; a variable missing altogether
         * makes the engine refuse any expression that reads it. So pass null for "no value".
         *
         * @param variables values by name; null means none
         * @return what happened, including when no rule matched
         * @throws DmnHitPolicyViolationException when a table's hit policy refuses the rules that matched
         * @throws DmnEvaluationException         when the engine cannot evaluate an expression
         */
        public Evaluation evaluate(Map<String, ?> variables) {
            VariableMap vars = Variables.createVariables();
            if (variables != null) {
                vars.putAll(variables);
            }
            Evaluation evaluation;
            try {
                DmnDecisionResult result = evaluator.engine.evaluateDecision(decision, vars);
                evaluation = new Evaluation(decision.getKey(), result, evaluator.handOver.event.get());
            } catch (DmnEvaluationException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new DmnEvaluationException("Error evaluating decision '" + decision.getKey() + "'", e);
            } finally {
                evaluator.handOver.event.remove();
            }
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug(evaluation.toJson());
            }
            return evaluation;
        }
    }

    // --- loading ---------------------------------------------------------------------------------

    public DmnDecisionEvaluator loadRule(Path dmnFile, String decisionKey) {
        return find(load(read(dmnFile)), decisionKey, "DMN file " + dmnFile);
    }

    public DmnDecisionEvaluator loadRuleFromString(String dmnXml, String decisionKey) {
        return find(load(stream(dmnXml)), decisionKey, GIVEN_DMN);
    }

    /**
     * Every decision of the file, by id in document order, from one parse. Decisions that require
     * others are linked to them, so any of them can be evaluated with its chain.
     */
    public Map<String, DmnDecisionEvaluator> loadDecisionsFromString(String dmnXml) {
        return load(stream(dmnXml));
    }

    public List<String> loadAllDecisionKeys(Path dmnFile) {
        return decisionKeys(Dmn.readModelFromStream(read(dmnFile)));
    }

    public List<String> loadAllDecisionKeysFromString(String dmnXml) {
        return decisionKeys(Dmn.readModelFromStream(stream(dmnXml)));
    }

    /** The rules of a decision table in table order; none for a decision that is not a table. */
    public List<RuleInfo> loadAllRules(Path dmnFile, String decisionKey) {
        return rules(Dmn.readModelFromStream(read(dmnFile)), decisionKey, "DMN file " + dmnFile);
    }

    /** The rules of a decision table in table order; none for a decision that is not a table. */
    public List<RuleInfo> loadAllRulesFromString(String dmnXml, String decisionKey) {
        return rules(Dmn.readModelFromStream(stream(dmnXml)), decisionKey, GIVEN_DMN);
    }

    /** Reads, checks and parses a file once; every way of loading a decision to evaluate comes here. */
    private Map<String, DmnDecisionEvaluator> load(InputStream in) {
        DmnModelInstance model = Dmn.readModelFromStream(in);
        DmnSafety.requireFeelOnly(model);
        Map<String, DmnDecisionEvaluator> decisions = new LinkedHashMap<String, DmnDecisionEvaluator>();
        for (DmnDecision decision : engine.parseDecisions(model)) {
            decisions.put(decision.getKey(), new DmnDecisionEvaluator(decision, this));
        }
        return Collections.unmodifiableMap(decisions);
    }

    private static DmnDecisionEvaluator find(Map<String, DmnDecisionEvaluator> decisions, String key, String source) {
        DmnDecisionEvaluator decision = decisions.get(key);
        if (decision == null) {
            throw new DmnDecisionNotFoundException(key, source, decisions.keySet());
        }
        return decision;
    }

    private static List<String> decisionKeys(DmnModelInstance model) {
        List<String> keys = new ArrayList<String>();
        for (Decision decision : model.getModelElementsByType(Decision.class)) {
            keys.add(decision.getId());
        }
        return keys;
    }

    private static List<RuleInfo> rules(DmnModelInstance model, String decisionKey, String source) {
        Decision decision = null;
        for (Decision candidate : model.getModelElementsByType(Decision.class)) {
            if (decisionKey.equals(candidate.getId())) {
                decision = candidate;
            }
        }
        if (decision == null) {
            throw new DmnDecisionNotFoundException(decisionKey, source, decisionKeys(model));
        }
        Collection<DecisionTable> tables = decision.getChildElementsByType(DecisionTable.class);
        if (tables.isEmpty()) {
            return Collections.emptyList();
        }
        List<RuleInfo> rules = new ArrayList<RuleInfo>();
        for (Rule rule : tables.iterator().next().getRules()) {
            List<String> inputEntries = new ArrayList<String>();
            for (InputEntry entry : rule.getInputEntries()) {
                inputEntries.add(entry.getTextContent());
            }
            List<String> outputEntries = new ArrayList<String>();
            for (OutputEntry entry : rule.getOutputEntries()) {
                outputEntries.add(entry.getTextContent());
            }
            rules.add(new RuleInfo(rule.getId(), inputEntries, outputEntries));
        }
        return rules;
    }

    private static InputStream stream(String dmnXml) {
        return new ByteArrayInputStream(dmnXml.getBytes(StandardCharsets.UTF_8));
    }

    /** Bytes rather than a string, so the parser honours the encoding the file declares. */
    private static InputStream read(Path dmnFile) {
        try {
            return new ByteArrayInputStream(Files.readAllBytes(dmnFile));
        } catch (NoSuchFileException e) {
            throw new DmnFileNotFoundException(dmnFile.toString(), e);
        } catch (IOException e) {
            throw new UncheckedIOException("could not read DMN file " + dmnFile, e);
        }
    }

    // --- hit policies ----------------------------------------------------------------------------

    /**
     * The engine's own hit policies, except that a refusal names the rules it refused as data. The
     * engine puts them only into its message, as the rules' toString; callers pointing at the rules
     * would have to parse that.
     */
    private static final class NamingHitPolicies implements DmnHitPolicyHandlerRegistry {
        private final DmnHitPolicyHandlerRegistry builtIn = new DefaultHitPolicyHandlerRegistry();

        @Override
        public DmnHitPolicyHandler getHandler(HitPolicy hitPolicy, BuiltinAggregator aggregator) {
            final DmnHitPolicyHandler handler = builtIn.getHandler(hitPolicy, aggregator);
            if (handler == null) {
                return null;
            }
            return new DmnHitPolicyHandler() {
                @Override
                public DmnDecisionTableEvaluationEvent apply(DmnDecisionTableEvaluationEvent event) {
                    try {
                        return handler.apply(event);
                    } catch (DmnHitPolicyException e) {
                        List<String> ids = new ArrayList<String>();
                        for (DmnEvaluatedDecisionRule rule : event.getMatchingRules()) {
                            ids.add(rule.getId());
                        }
                        throw new DmnHitPolicyViolationException(event.getDecisionTable().getKey(),
                                name(handler.getHitPolicyEntry()), ids, e);
                    }
                }

                @Override
                public HitPolicyEntry getHitPolicyEntry() {
                    return handler.getHitPolicyEntry();
                }
            };
        }

        @Override
        public void addHandler(HitPolicy hitPolicy, BuiltinAggregator aggregator, DmnHitPolicyHandler handler) {
            builtIn.addHandler(hitPolicy, aggregator, handler);
        }

        private static String name(HitPolicyEntry entry) {
            return entry.getHitPolicy() + (entry.getAggregator() == null ? "" : " " + entry.getAggregator());
        }
    }

    // --- values and errors -----------------------------------------------------------------------

    public static class RuleInfo {
        public final String ruleId;
        public final List<String> inputEntries;
        public final List<String> outputEntries;

        public RuleInfo(String ruleId, List<String> inputEntries, List<String> outputEntries) {
            this.ruleId = ruleId;
            this.inputEntries = inputEntries;
            this.outputEntries = outputEntries;
        }
    }

    public static class DmnFileNotFoundException extends RuntimeException {
        public DmnFileNotFoundException(String file, Throwable cause) {
            super("DMN file not found: " + file, cause);
        }
    }

    public static class DmnDecisionNotFoundException extends RuntimeException {
        public DmnDecisionNotFoundException(String decision, String source, Collection<String> decisions) {
            super("Decision '" + decision + "' is not in " + source
                    + (decisions.isEmpty() ? ", which has no decisions" : "; its decisions are " + decisions));
        }
    }

    /** The engine could not evaluate a decision; the cause is the engine's own error. */
    public static class DmnEvaluationException extends RuntimeException {
        public DmnEvaluationException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * A table's hit policy refused the rules that matched: under "unique" more than one matched, under
     * "any" they gave different results, or a "collect" aggregation could not combine their values.
     */
    public static class DmnHitPolicyViolationException extends DmnEvaluationException {
        /** The decision whose table refused. */
        public final String decisionKey;
        /** As DMN names it, aggregation included, e.g. "UNIQUE" or "COLLECT SUM". */
        public final String hitPolicy;
        /** The rules that matched, in table order. */
        public final List<String> ruleIds;

        public DmnHitPolicyViolationException(String decisionKey, String hitPolicy, List<String> ruleIds, Throwable cause) {
            super(describe(decisionKey, hitPolicy, ruleIds, cause), cause);
            this.decisionKey = decisionKey;
            this.hitPolicy = hitPolicy;
            this.ruleIds = Collections.unmodifiableList(new ArrayList<String>(ruleIds));
        }

        private static String describe(String decisionKey, String hitPolicy, List<String> ruleIds, Throwable cause) {
            if ("UNIQUE".equals(hitPolicy)) {
                return "decision '" + decisionKey + "' allows one rule to match (hit policy UNIQUE), but rules "
                        + ruleIds + " matched";
            }
            if ("ANY".equals(hitPolicy)) {
                return "the rules of decision '" + decisionKey + "' that match must give the same result (hit policy ANY), but rules "
                        + ruleIds + " differ";
            }
            return "decision '" + decisionKey + "' (hit policy " + hitPolicy + ") could not combine rules " + ruleIds
                    + ": " + cause.getMessage();
        }
    }
}
