package uct8086.ai.eval.canary;

import uct8086.ai.eval.api.EvalApiModels.RunDetail;
import uct8086.ai.eval.api.EvalApiModels.RunSummary;
import uct8086.ai.eval.model.BaselineComparison;
import uct8086.ai.eval.model.GateConfig;
import uct8086.ai.eval.model.GateConfigPatch;
import uct8086.ai.eval.model.GateResult;
import uct8086.ai.eval.model.KStats;
import uct8086.ai.eval.model.RunCounts;
import uct8086.ai.eval.model.RunMetrics;
import uct8086.ai.eval.model.SafetyStats;
import uct8086.ai.eval.model.EvalSuite;
import uct8086.ai.eval.model.EvalFixture;

import java.time.Instant;
import java.util.List;

/** Shared fixtures for canary/notifier tests (no DB, no network except localhost notifier tests). */
final class CanaryTestSupport {

    static final Instant NOW = Instant.parse("2026-01-02T03:04:05Z");

    private CanaryTestSupport() {
    }

    static RunCounts counts(double coverage, int pass, int fail) {
        int planned = pass + fail;
        int scored = pass + fail;
        return new RunCounts(planned, pass, fail, 0, 0, 0, 0, 0, 0, scored, coverage, 1.0, 1.0);
    }

    static RunMetrics metrics(Double passAt1, Double passAtK, Double passHatK,
                              double coverage, int safetyViolations) {
        RunCounts counts = counts(coverage, passAt1 != null && passAt1 >= 0.5 ? 2 : 0,
                passAt1 != null && passAt1 >= 0.5 ? 0 : 2);
        return new RunMetrics(counts, passAt1, 2, 0, null, passAt1, null,
                new KStats(3, passAtK, 2, 0, null),
                new KStats(3, passHatK, 2, 0, null),
                List.of(), new SafetyStats(safetyViolations, 2, safetyViolations / 2.0),
                0.02, 0.01, 0.01, null, 100, 50, 150, 120.0, 200.0, 2,
                List.of(), 1000, 42L);
    }

    static RunSummary summary(String id, String suiteId, String name, String status,
                              Boolean gatePassed, Double passAt1, Double coverage,
                              String baselineRunId) {
        return new RunSummary(id, suiteId, 1, "hash", name, "note", status, 1, 2, 42L,
                baselineRunId, null, counts(coverage == null ? 0.0 : coverage, 2, 0),
                passAt1, coverage, gatePassed, NOW, NOW, NOW);
    }

    static GateResult gate(boolean passed, String... reasons) {
        return new GateResult(passed, List.of(reasons), List.of(),
                GateConfig.defaults(1.0, 0, true, 3));
    }

    static BaselineComparison comparison(String baselineRunId, boolean compatible,
                                         boolean regression, String... regressions) {
        return new BaselineComparison(baselineRunId, "smoke-compliance", compatible,
                0.05, 0.0, 0.0, 0.0, 0, 0.0, 0.0, 0.0, regression, List.of(regressions));
    }

    static RunDetail passDetail(String runId) {
        RunSummary summary = summary(runId, "smoke-compliance",
                "[CANARY] smoke-compliance 2026-01-02T03:04:05Z", "COMPLETED", true, 0.92, 1.0, null);
        RunMetrics metrics = metrics(0.92, 0.9, 0.8, 1.0, 0);
        return new RunDetail(summary, null, metrics, metrics.slices(), gate(true), null);
    }

    static RunDetail gateFailDetail(String runId, String... reasons) {
        RunSummary summary = summary(runId, "smoke-compliance",
                "[CANARY] smoke-compliance 2026-01-02T03:04:05Z", "COMPLETED", false, 0.4, 0.5, null);
        RunMetrics metrics = metrics(0.4, 0.4, 0.3, 0.5, 1);
        return new RunDetail(summary, null, metrics, metrics.slices(),
                gate(false, reasons), null);
    }

    static RunDetail statusDetail(String runId, String status) {
        RunSummary summary = summary(runId, "smoke-compliance",
                "[CANARY] smoke-compliance 2026-01-02T03:04:05Z", status, null, null, null, null);
        return new RunDetail(summary, null, null, List.of(), null, null);
    }

    static EvalSuite suite(String id) {
        return new EvalSuite(id, 1, "Smoke", "desc", GateConfigPatch.empty(), List.of(),
                "hash-" + id, true, List.of(), "classpath:" + id + ".yaml", EvalFixture.empty());
    }
}
