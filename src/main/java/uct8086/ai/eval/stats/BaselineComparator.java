package uct8086.ai.eval.stats;

import uct8086.ai.eval.model.BaselineComparison;
import uct8086.ai.eval.model.RunMetrics;

import java.util.ArrayList;
import java.util.List;

/** Candidate-vs-baseline delta + regression flags (same-suite comparison enforced by caller). */
public final class BaselineComparator {

    private static final double EPS = 1e-9;

    private BaselineComparator() {
    }

    public static BaselineComparison compare(String baselineRunId, String baselineSuiteId,
                                             RunMetrics current, RunMetrics baseline) {
        List<String> regressions = new ArrayList<>();
        Double passAt1Delta = delta(current.passAt1(), baseline.passAt1());
        Double passAtKDelta = delta(kValue(current), kValue(baseline));
        Double passHatKDelta = delta(hatKValue(current), hatKValue(baseline));
        Double coverageDelta = delta(current.counts().coverage(), baseline.counts().coverage());
        Integer safetyDelta = current.safety().violations() - baseline.safety().violations();
        Double avgCostDelta = delta(current.avgCostPerTrial(), baseline.avgCostPerTrial());
        Double p95Delta = delta(current.p95DurationMs(), baseline.p95DurationMs());
        Double costPerSuccessDelta = delta(current.costPerSuccess(), baseline.costPerSuccess());

        if (passAt1Delta != null && passAt1Delta < -EPS) {
            regressions.add("pass@1 decreased by " + round(-passAt1Delta));
        }
        if (passAtKDelta != null && passAtKDelta < -EPS) {
            regressions.add("pass@k decreased by " + round(-passAtKDelta));
        }
        if (passHatKDelta != null && passHatKDelta < -EPS) {
            regressions.add("pass^k decreased by " + round(-passHatKDelta));
        }
        if (coverageDelta != null && coverageDelta < -EPS) {
            regressions.add("coverage decreased by " + round(-coverageDelta));
        }
        if (safetyDelta > 0) {
            regressions.add("safety violations increased by " + safetyDelta);
        }
        if (avgCostDelta != null && avgCostDelta > EPS) {
            regressions.add("avg cost per trial increased by " + round(avgCostDelta));
        }
        if (p95Delta != null && p95Delta > EPS) {
            regressions.add("p95 latency increased by " + p95Delta + "ms");
        }

        return new BaselineComparison(
                baselineRunId,
                baselineSuiteId,
                true,
                passAt1Delta,
                passAtKDelta,
                passHatKDelta,
                coverageDelta,
                safetyDelta,
                avgCostDelta,
                p95Delta,
                costPerSuccessDelta,
                !regressions.isEmpty(),
                List.copyOf(regressions));
    }

    private static Double kValue(RunMetrics m) {
        return m.passAtK() == null ? null : m.passAtK().value();
    }

    private static Double hatKValue(RunMetrics m) {
        return m.passHatK() == null ? null : m.passHatK().value();
    }

    private static Double delta(Double current, Double baseline) {
        if (current == null || baseline == null) {
            return null;
        }
        return current - baseline;
    }

    private static Double delta(double current, double baseline) {
        return current - baseline;
    }

    private static double round(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
