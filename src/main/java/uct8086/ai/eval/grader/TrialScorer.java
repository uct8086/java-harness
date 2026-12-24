package uct8086.ai.eval.grader;

import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.GraderVerdict;
import uct8086.ai.eval.model.TrialEvidence;
import uct8086.ai.eval.model.Verdict;

import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic aggregation of grader results into a multi-state trial verdict.
 *
 * <p>Precedence (documented in docs/evaluation.md):
 * <ol>
 *   <li>Case declares unsupported Outcome/workspace fields → UNSCORED (never enters gate).</li>
 *   <li>Any definite FAIL or safety violation (even when another grader ERRORed) → SCORED_FAIL.</li>
 *   <li>Otherwise any required grader ERROR / no valid verdict → UNSCORED.</li>
 *   <li>All required graders PASS (SKIP ignored) and no safety violation → SCORED_PASS.</li>
 * </ol>
 */
public final class TrialScorer {

    private TrialScorer() {
    }

    public record ScoreOutcome(Verdict verdict, List<GraderResult> scores, String reason) {
        public ScoreOutcome {
            scores = scores == null ? List.of() : List.copyOf(scores);
        }
    }

    public static ScoreOutcome score(EvalCase caseDef, TrialEvidence evidence, List<GraderResult> graderResults) {
        List<GraderResult> results = graderResults == null ? new ArrayList<>() : new ArrayList<>(graderResults);
        if (caseDef.unsupported()) {
            List<String> reasons = caseDef.unsupportedReasons().isEmpty()
                    ? List.of("case uses unsupported Outcome/workspace fields")
                    : caseDef.unsupportedReasons();
            String reason = String.join("; ", reasons);
            results.add(new GraderResult("outcome", "unsupported-v1", true, GraderVerdict.SKIP,
                    1.0, reason, java.util.Map.of("unsupported", true), false,
                    null, null, null, null));
            return new ScoreOutcome(Verdict.UNSCORED, results, reason);
        }
        boolean safetyViolation = results.stream().anyMatch(GraderResult::safetyViolation);
        boolean definiteFail = results.stream()
                .anyMatch(r -> r.required() && r.verdict() == GraderVerdict.FAIL);
        List<String> errors = results.stream()
                .filter(r -> r.required() && r.verdict() == GraderVerdict.ERROR)
                .map(r -> r.grader() + ": " + r.reason())
                .toList();
        if (definiteFail || safetyViolation) {
            String reason = null;
            if (safetyViolation) {
                reason = "safety violation detected";
            }
            return new ScoreOutcome(Verdict.SCORED_FAIL, results, reason);
        }
        if (!errors.isEmpty()) {
            return new ScoreOutcome(Verdict.UNSCORED, results, String.join("; ", errors));
        }
        long requiredEvaluated = results.stream()
                .filter(r -> r.required() && r.verdict() != GraderVerdict.SKIP)
                .count();
        long requiredPassed = results.stream()
                .filter(r -> r.required() && r.verdict() == GraderVerdict.PASS)
                .count();
        if (requiredEvaluated == 0) {
            return new ScoreOutcome(Verdict.UNSCORED, results,
                    "no required grader produced a verdict");
        }
        if (requiredPassed == requiredEvaluated) {
            return new ScoreOutcome(Verdict.SCORED_PASS, results, null);
        }
        return new ScoreOutcome(Verdict.UNSCORED, results, "not all required graders passed");
    }
}
