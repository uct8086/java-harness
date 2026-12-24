package uct8086.ai.eval.stats;

import org.junit.jupiter.api.Test;
import uct8086.ai.eval.model.BaselineComparison;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GateConfig;
import uct8086.ai.eval.model.RunMetrics;
import uct8086.ai.eval.model.TrialRecord;
import uct8086.ai.eval.model.Verdict;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;
import static uct8086.ai.eval.EvalTestSupport.trial;

class BaselineComparatorTest {

    private static final GateConfig GATE = GateConfig.defaults(1.0, 0, true, 2);
    private final StatsCalculator calc = new StatsCalculator(50, 42);

    private RunMetrics metrics(boolean pass, double cost, long duration, boolean safety) {
        EvalCase c = caseBuilder("c1").build();
        List<TrialRecord> trials = List.of(
                trial(c, 1, pass ? Verdict.SCORED_PASS : Verdict.SCORED_FAIL, duration, cost, safety),
                trial(c, 2, pass ? Verdict.SCORED_PASS : Verdict.SCORED_FAIL, duration, cost, false));
        return calc.compute(trials, 2, GATE);
    }

    @Test
    void reportsDeltasAndRegressionFlags() {
        RunMetrics baseline = metrics(true, 0.1, 100, false);
        RunMetrics candidate = metrics(false, 0.2, 300, true);
        BaselineComparison cmp = BaselineComparator.compare("base-run", "suite-1", candidate, baseline);
        assertThat(cmp.compatible()).isTrue();
        assertThat(cmp.passAt1Delta()).isCloseTo(-1.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(cmp.coverageDelta()).isCloseTo(0.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(cmp.safetyViolationDelta()).isEqualTo(1);
        assertThat(cmp.avgCostDelta()).isCloseTo(0.1, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(cmp.p95LatencyDelta()).isCloseTo(200.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(cmp.regression()).isTrue();
        assertThat(cmp.regressions()).anyMatch(s -> s.contains("pass@1"))
                .anyMatch(s -> s.contains("safety"))
                .anyMatch(s -> s.contains("p95"));
    }

    @Test
    void equalOrImprovedMetricsHaveNoRegression() {
        RunMetrics baseline = metrics(false, 0.2, 300, false);
        RunMetrics candidate = metrics(true, 0.1, 100, false);
        BaselineComparison cmp = BaselineComparator.compare("base-run", "suite-1", candidate, baseline);
        assertThat(cmp.regression()).isFalse();
        assertThat(cmp.regressions()).isEmpty();
        assertThat(cmp.passAt1Delta()).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-9));
    }
}
