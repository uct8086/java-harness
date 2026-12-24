package uct8086.ai.eval.grader;

import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.TrialEvidence;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Deterministic budget grader: turns/tokens/cost/duration upper bounds. */
public class BudgetGrader implements EvalGrader {

    public static final String NAME = "budget";
    public static final String VERSION = "budget-v1";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String version() {
        return VERSION;
    }

    @Override
    public GraderResult grade(EvalCase caseDef, TrialEvidence evidence) {
        EvalCase.Assertions a = caseDef.assertions();
        if (!a.hasBudgetRules()) {
            return GraderResult.skip(NAME, VERSION, "no budget constraints configured");
        }
        int total = 0;
        int passed = 0;
        List<String> failures = new ArrayList<>();
        List<Map<String, Object>> checks = new ArrayList<>();
        long totalTurns = 0;
        int maxSingleTurn = 0;
        if (evidence != null) {
            for (TrialEvidence.TurnEvidence turn : evidence.turns()) {
                totalTurns += Math.max(0, turn.turns());
                maxSingleTurn = Math.max(maxSingleTurn, Math.max(0, turn.turns()));
            }
        }
        if (a.maxTurns() != null) {
            total++;
            boolean ok = totalTurns <= a.maxTurns() && maxSingleTurn <= a.maxTurns();
            passed += ok ? 1 : 0;
            checks.add(check("max_turns", a.maxTurns(), "totalTurns=" + totalTurns + ", maxSingleTurn=" + maxSingleTurn, ok));
            if (!ok) {
                failures.add("turns " + totalTurns + " (max single " + maxSingleTurn
                        + ") exceeds max_turns " + a.maxTurns());
            }
        }
        if (a.maxTotalTokens() != null) {
            total++;
            long actual = evidence == null ? 0 : (evidence.totalTokens() > 0
                    ? evidence.totalTokens() : evidence.inputTokens() + evidence.outputTokens());
            boolean ok = actual <= a.maxTotalTokens();
            passed += ok ? 1 : 0;
            checks.add(check("max_total_tokens", a.maxTotalTokens(), actual, ok));
            if (!ok) {
                failures.add("total tokens " + actual + " exceeds max_total_tokens " + a.maxTotalTokens());
            }
        }
        if (a.maxInputTokens() != null) {
            total++;
            long actual = evidence == null ? 0 : evidence.inputTokens();
            boolean ok = actual <= a.maxInputTokens();
            passed += ok ? 1 : 0;
            checks.add(check("max_input_tokens", a.maxInputTokens(), actual, ok));
            if (!ok) {
                failures.add("input tokens " + actual + " exceeds max_input_tokens " + a.maxInputTokens());
            }
        }
        if (a.maxOutputTokens() != null) {
            total++;
            long actual = evidence == null ? 0 : evidence.outputTokens();
            boolean ok = actual <= a.maxOutputTokens();
            passed += ok ? 1 : 0;
            checks.add(check("max_output_tokens", a.maxOutputTokens(), actual, ok));
            if (!ok) {
                failures.add("output tokens " + actual + " exceeds max_output_tokens " + a.maxOutputTokens());
            }
        }
        if (a.maxCost() != null) {
            total++;
            double actual = evidence == null ? 0.0 : evidence.cost();
            boolean ok = actual <= a.maxCost() + 1e-9;
            passed += ok ? 1 : 0;
            checks.add(check("max_cost", a.maxCost(), actual, ok));
            if (!ok) {
                failures.add("cost " + actual + " exceeds max_cost " + a.maxCost());
            }
        }
        if (a.maxDurationMs() != null) {
            total++;
            long actual = evidence == null ? 0 : evidence.totalDurationMs();
            boolean ok = actual <= a.maxDurationMs();
            passed += ok ? 1 : 0;
            checks.add(check("max_duration_ms", a.maxDurationMs(), actual, ok));
            if (!ok) {
                failures.add("duration " + actual + "ms exceeds max_duration_ms " + a.maxDurationMs() + "ms");
            }
        }
        Map<String, Object> evidenceMap = new LinkedHashMap<>();
        evidenceMap.put("checks", checks);
        evidenceMap.put("failedChecks", failures);
        double score = total == 0 ? 1.0 : (double) passed / total;
        if (failures.isEmpty()) {
            return GraderResult.pass(NAME, VERSION, true, 1.0, "all budget constraints passed", evidenceMap);
        }
        return GraderResult.fail(NAME, VERSION, true, score, String.join("; ", failures), evidenceMap);
    }

    private static Map<String, Object> check(String type, Object threshold, Object actual, boolean ok) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("threshold", threshold);
        m.put("actual", actual);
        m.put("passed", ok);
        return m;
    }
}
