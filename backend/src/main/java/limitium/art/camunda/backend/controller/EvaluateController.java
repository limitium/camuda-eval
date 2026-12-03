package limitium.art.camunda.backend.controller;

import limitium.art.camunda.backend.service.TestExecutionService;
import limitium.art.camunda.evaluator.DmnEvaluator;
import limitium.art.camunda.evaluator.Evaluation;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Evaluates one decision of the given content, saved or not, so a table can be tried while it is
 * being changed. Says which rules matched in every table the evaluation went through, so the grid
 * can point at them.
 */
@RestController
@RequestMapping("/api/evaluate")
public class EvaluateController {

    public static class EvaluateRequest {
        public String dmnXml;
        public String decision;
        public Map<String, Object> inputs;
    }

    private final TestExecutionService evaluations;

    public EvaluateController(TestExecutionService evaluations) {
        this.evaluations = evaluations;
    }

    @PostMapping
    public ResponseEntity<?> evaluate(@RequestBody EvaluateRequest request) {
        if (request == null || request.dmnXml == null || request.decision == null) {
            throw ApiException.badRequest("content and decision are required");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        try {
            Evaluation evaluation = evaluations.evaluate(request.dmnXml, request.decision, request.inputs);
            List<Map<String, Object>> rows = new ArrayList<>();
            evaluation.result().getResultList().forEach(entry -> rows.add(new LinkedHashMap<>(entry)));
            body.put("results", rows);
            body.put("matched", matched(evaluation));
            // No rule matching is an answer, not a failure.
            body.put("noMatch", !evaluation.matched());
        } catch (DmnEvaluator.DmnHitPolicyViolationException e) {
            body.put("results", Collections.emptyList());
            body.put("matched", Collections.emptyList());
            body.put("noMatch", false);
            if ("UNIQUE".equals(e.hitPolicy) && request.decision.equals(e.decisionKey)) {
                // Several rules matching a table that allows one is a fact about the rules, so name them.
                body.put("overlap", e.ruleIds);
                body.put("error", null);
            } else {
                body.put("error", e.getMessage());
            }
        } catch (RuntimeException e) {
            body.put("results", Collections.emptyList());
            body.put("matched", Collections.emptyList());
            body.put("noMatch", false);
            body.put("error", TestExecutionService.rootMessage(e));
        }
        return ResponseEntity.ok(body);
    }

    /** Every table the evaluation went through, required ones first, with the rules that decided. */
    private static List<Map<String, String>> matched(Evaluation evaluation) {
        List<Map<String, String>> out = new ArrayList<>();
        evaluation.matchedRules().forEach((decision, rules) -> rules.forEach(rule -> {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("decision", decision);
            m.put("rule", rule);
            out.add(m);
        }));
        return out;
    }
}
