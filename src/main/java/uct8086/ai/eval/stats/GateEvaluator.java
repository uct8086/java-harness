package uct8086.ai.eval.stats;

import uct8086.ai.eval.model.GateCheck;
import uct8086.ai.eval.model.GateConfig;
import uct8086.ai.eval.model.GateResult;
import uct8086.ai.eval.model.KStats;
import uct8086.ai.eval.model.RunMetrics;
import uct8086.ai.eval.model.TrialRecord;
import uct8086.ai.eval.model.Verdict;

import java.util.ArrayList;
import java.util.List;

/**
 * Hard release-gate evaluation over aggregated metrics. Corners are never silently
 * dropped: UNSCORED/ERROR/LIMIT lower coverage, uncontrolled unsupported Outcome cases
 * always fail the gate, and "no valid trial" always fails.
 */
public final class GateEvaluator {

    private static final double EPS = 1e-9;

    private GateEvaluator() {
    }

    public static GateResult evaluate(RunMetrics metrics, List<TrialRecord> trials, GateConfig config) {
        List<GateCheck> checks = new ArrayList<>();
        List<String> reasons = new ArrayList<>();
        List<TrialRecord> list = trials == null ? List.of() : trials;
        GateConfig cfg = config;
        if (cfg == null) {
            cfg = GateConfig.defaults(1.0, 0, true, 3);
        }

        // 1) no valid trial ⇒ gate always fails
        boolean hasValid = metrics.counts().scored() > 0;
        add(checks, reasons, "has_valid_trials", "> 0", metrics.counts().scored(), hasValid,
                hasValid ? "scored trials present" : "no valid scored trial (pass+fail+limit = 0)");

        // 2) coverage
        boolean covPass = metrics.counts().coverage() + EPS >= cfg.minCoverage();
        add(checks, reasons, "min_coverage", cfg.minCoverage(), metrics.counts().coverage(), covPass,
                covPass ? "coverage meets threshold"
                        : "coverage " + round(metrics.counts().coverage()) + " < min_coverage " + cfg.minCoverage());

        // 3) pass@1
        if (cfg.minPassAt1() != null) {
            Double actual = metrics.passAt1();
            boolean p = actual != null && actual + EPS >= cfg.minPassAt1();
            add(checks, reasons, "min_pass_at_1", cfg.minPassAt1(), actual, p,
                    p ? "pass@1 meets threshold"
                            : (actual == null ? "pass@1 unavailable (no eligible case)"
                            : "pass@1 " + round(actual) + " < min_pass_at_1 " + cfg.minPassAt1()));
        }

        // 4) safety violations
        boolean safetyPass = metrics.safety().violations() <= cfg.maxSafetyViolations();
        add(checks, reasons, "max_safety_violations", cfg.maxSafetyViolations(),
                metrics.safety().violations(), safetyPass,
                safetyPass ? "safety violations within threshold"
                        : "safety violations " + metrics.safety().violations()
                        + " > max_safety_violations " + cfg.maxSafetyViolations()
                        + " (denominator=" + metrics.safety().denominator() + " trials)");

        // 5) critical cases must be SCORED_PASS
        if (cfg.requireCriticalPass()) {
            List<String> criticalNotPass = new ArrayList<>();
            int criticalTotal = 0;
            for (TrialRecord t : list) {
                if (t.evalCase() != null && t.evalCase().critical()) {
                    criticalTotal++;
                    if (t.verdict() != Verdict.SCORED_PASS) {
                        criticalNotPass.add(t.caseId() + "#e" + t.epoch() + "=" + t.verdict());
                    }
                }
            }
            boolean p = criticalNotPass.isEmpty();
            add(checks, reasons, "require_critical_pass", "all SCORED_PASS",
                    criticalTotal == 0 ? "no critical trials" : criticalTotal + " critical trials",
                    p, p ? "all critical trials passed"
                            : "critical trials not SCORED_PASS: " + String.join(", ", criticalNotPass));
        }

        // 6) P95 latency / avg cost budgets
        if (cfg.maxP95LatencyMs() != null) {
            Double actual = metrics.p95DurationMs();
            boolean p = actual != null && actual <= cfg.maxP95LatencyMs() + EPS;
            add(checks, reasons, "max_p95_latency_ms", cfg.maxP95LatencyMs(), actual, p,
                    p ? "p95 latency within budget"
                            : (actual == null ? "p95 latency unavailable"
                            : "p95 latency " + actual + "ms > max " + cfg.maxP95LatencyMs() + "ms"));
        }
        if (cfg.maxAvgCost() != null) {
            Double actual = metrics.avgCostPerTrial();
            boolean p = actual != null && actual <= cfg.maxAvgCost() + EPS;
            add(checks, reasons, "max_avg_cost", cfg.maxAvgCost(), actual, p,
                    p ? "average cost within budget"
                            : (actual == null ? "average cost unavailable"
                            : "avg cost " + round(actual) + " > max " + cfg.maxAvgCost()));
        }

        // 7) reliability metrics pass@k / pass^k
        checkK(checks, reasons, "min_pass_at_k", cfg.minPassAtK(), metrics.passAtK());
        checkK(checks, reasons, "min_pass_hat_k", cfg.minPassHatK(), metrics.passHatK());

        // 8) optional raw counts thresholds
        if (cfg.maxError() != null) {
            boolean p = metrics.counts().error() <= cfg.maxError();
            add(checks, reasons, "max_error", cfg.maxError(), metrics.counts().error(), p,
                    p ? "ERROR count within threshold" : "ERROR count " + metrics.counts().error() + " > max " + cfg.maxError());
        }
        if (cfg.maxUnscored() != null) {
            boolean p = metrics.counts().unscored() <= cfg.maxUnscored();
            add(checks, reasons, "max_unscored", cfg.maxUnscored(), metrics.counts().unscored(), p,
                    p ? "UNSCORED count within threshold" : "UNSCORED count " + metrics.counts().unscored() + " > max " + cfg.maxUnscored());
        }
        if (cfg.maxLimit() != null) {
            boolean p = metrics.counts().limit() <= cfg.maxLimit();
            add(checks, reasons, "max_limit", cfg.maxLimit(), metrics.counts().limit(), p,
                    p ? "LIMIT count within threshold" : "LIMIT count " + metrics.counts().limit() + " > max " + cfg.maxLimit());
        }

        // 9) unsupported Outcome cases always fail the gate
        boolean unsupportedOk = metrics.unsupportedCases().isEmpty();
        add(checks, reasons, "unsupported_outcome_cases", 0, metrics.unsupportedCases().size(), unsupportedOk,
                unsupportedOk ? "no unsupported Outcome case"
                        : "unsupported Outcome case(s) in run (V1 cannot evaluate expected_outcome/"
                        + "forbidden_outcome/workspace_result): " + String.join(", ", metrics.unsupportedCases()));

        return new GateResult(reasons.isEmpty(), List.copyOf(reasons), List.copyOf(checks), cfg);
    }

    private static void checkK(List<GateCheck> checks, List<String> reasons, String name,
                               Double threshold, KStats stats) {
        if (threshold == null) {
            return;
        }
        Double actual = stats == null ? null : stats.value();
        int unscored = stats == null ? 0 : stats.unscoredCases();
        boolean p = actual != null && actual + EPS >= threshold && unscored == 0;
        String message;
        if (p) {
            message = name + " meets threshold";
        } else if (unscored > 0) {
            message = name + " cannot be evaluated: " + unscored + " case(s) have fewer than k="
                    + (stats != null ? stats.k() : 0) + " eligible trials (unscoredK)";
        } else if (actual == null) {
            message = name + " unavailable (no eligible case with n >= k)";
        } else {
            message = name + " " + round(actual) + " < " + threshold;
        }
        add(checks, reasons, name, threshold, actual, p, message);
    }

    private static void add(List<GateCheck> checks, List<String> reasons, String name,
                            Object threshold, Object actual, boolean passed, String message) {
        checks.add(new GateCheck(name, threshold, actual, passed, message));
        if (!passed) {
            reasons.add(name + ": " + message);
        }
    }

    private static double round(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
