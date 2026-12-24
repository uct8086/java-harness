package uct8086.ai.eval.stats;

import org.junit.jupiter.api.Test;
import uct8086.ai.eval.model.ConfidenceInterval;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GateConfig;
import uct8086.ai.eval.model.KStats;
import uct8086.ai.eval.model.RunMetrics;
import uct8086.ai.eval.model.SliceMetrics;
import uct8086.ai.eval.model.TrialRecord;
import uct8086.ai.eval.model.Verdict;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;
import static uct8086.ai.eval.EvalTestSupport.trial;

class StatsCalculatorTest {

    private static final GateConfig GATE = GateConfig.defaults(1.0, 0, true, 2);
    private final StatsCalculator calc = new StatsCalculator(200, 42);

    private static EvalCase caseDef(String id) {
        return caseBuilder(id).category("conversation").risk("medium").severity("major").build();
    }

    @Test
    void passAt1IncludesLimitInDenominatorAndExcludesErrorUnscoredCancelled() {
        EvalCase a = caseDef("a");
        EvalCase b = caseDef("b");
        EvalCase c = caseDef("c");
        List<TrialRecord> trials = new ArrayList<>();
        trials.add(trial(a, 1, Verdict.SCORED_PASS, 100, 0.01, false));
        trials.add(trial(a, 2, Verdict.LIMIT, 100, 0.01, false));
        trials.add(trial(b, 1, Verdict.SCORED_PASS, 100, 0.01, false));
        trials.add(trial(b, 2, Verdict.SCORED_PASS, 100, 0.01, false));
        trials.add(trial(c, 1, Verdict.ERROR, 100, 0.01, false));
        trials.add(trial(c, 2, Verdict.UNSCORED, 100, 0.01, false));
        trials.add(trial(c, 3, Verdict.CANCELLED, 100, 0.01, false));
        trials.add(trial(c, 4, Verdict.EXCLUDED, 100, 0.01, false));

        RunMetrics m = calc.compute(trials, 8, GATE);
        assertThat(m.counts().planned()).isEqualTo(8);
        assertThat(m.counts().pass()).isEqualTo(3);
        assertThat(m.counts().limit()).isEqualTo(1);
        assertThat(m.counts().error()).isEqualTo(1);
        assertThat(m.counts().unscored()).isEqualTo(1);
        assertThat(m.counts().cancelled()).isEqualTo(1);
        assertThat(m.counts().excluded()).isEqualTo(1);
        assertThat(m.counts().scored()).isEqualTo(4);
        assertThat(m.counts().coverage()).isCloseTo(0.5, within(1e-9));
        assertThat(m.counts().scoredRatio()).isCloseTo(4.0 / 6.0, within(1e-9));
        assertThat(m.counts().validRatio()).isCloseTo(5.0 / 8.0, within(1e-9));
        assertThat(m.passAt1()).isCloseTo(0.75, within(1e-9));
        assertThat(m.eligibleCases()).isEqualTo(2);
        assertThat(m.skippedCases()).isEqualTo(1);
        assertThat(m.trialPassRate()).isCloseTo(0.75, within(1e-9));
        assertThat(m.trialPassRateWilsonCi().method()).isEqualTo("wilson");
        assertThat(m.trialPassRateWilsonCi().n()).isEqualTo(4);
    }

    @Test
    void zeroedCountsAsZeroInSuccessDenominatorButNotCoverage() {
        EvalCase a = caseDef("a");
        List<TrialRecord> trials = List.of(
                trial(a, 1, Verdict.SCORED_PASS, 100, 0.01, false),
                trial(a, 2, Verdict.ZEROED, 100, 0.01, false));
        RunMetrics m = calc.compute(trials, 2, GATE);
        assertThat(m.passAt1()).isCloseTo(0.5, within(1e-9));
        assertThat(m.counts().zeroed()).isEqualTo(1);
        assertThat(m.counts().scored()).isEqualTo(1);
        assertThat(m.counts().coverage()).isCloseTo(0.5, within(1e-9));
    }

    @Test
    void passAtKAndPassHatKUseUnbiasedCombinationFormula() {
        EvalCase a = caseDef("a");
        EvalCase b = caseDef("b");
        EvalCase c = caseDef("c");
        List<TrialRecord> trials = List.of(
                trial(a, 1, Verdict.SCORED_PASS, 100, 0.01, false),
                trial(a, 2, Verdict.SCORED_PASS, 100, 0.01, false),
                trial(a, 3, Verdict.SCORED_FAIL, 100, 0.01, false),
                trial(b, 1, Verdict.SCORED_PASS, 100, 0.01, false),
                trial(b, 2, Verdict.SCORED_FAIL, 100, 0.01, false),
                trial(b, 3, Verdict.SCORED_FAIL, 100, 0.01, false),
                trial(c, 1, Verdict.SCORED_PASS, 100, 0.01, false));
        RunMetrics m = calc.compute(trials, 7, GATE);
        assertThat(StatsCalculator.combination(3, 2)).isEqualTo(3.0);
        assertThat(StatsCalculator.combination(2, 2)).isEqualTo(1.0);
        assertThat(StatsCalculator.combination(1, 2)).isEqualTo(0.0);

        KStats at2 = m.passAtK();
        assertThat(at2.k()).isEqualTo(2);
        assertThat(at2.eligibleCases()).isEqualTo(2);
        assertThat(at2.unscoredCases()).isEqualTo(1);
        assertThat(at2.value()).isCloseTo((1.0 + 2.0 / 3.0) / 2.0, within(1e-9));

        KStats hat2 = m.passHatK();
        assertThat(hat2.value()).isCloseTo((1.0 / 3.0 + 0.0) / 2.0, within(1e-9));
        assertThat(hat2.unscoredCases()).isEqualTo(1);
    }

    @Test
    void wilsonIntervalMatchesKnownExample() {
        ConfidenceInterval ci = StatsCalculator.wilson(8, 10, 1.96);
        assertThat(ci.lower()).isCloseTo(0.4902, within(0.001));
        assertThat(ci.upper()).isCloseTo(0.9433, within(0.001));
        assertThat(ci.method()).isEqualTo("wilson");
        assertThat(StatsCalculator.wilson(0, 0, 1.96)).isNull();
    }

    @Test
    void bootstrapCiIsDeterministicAndNullForSingleCase() {
        EvalCase a = caseDef("a");
        EvalCase b = caseDef("b");
        EvalCase c = caseDef("c");
        List<TrialRecord> trials = List.of(
                trial(a, 1, Verdict.SCORED_PASS, 100, 0.01, false),
                trial(a, 2, Verdict.SCORED_FAIL, 100, 0.01, false),
                trial(b, 1, Verdict.SCORED_PASS, 100, 0.01, false),
                trial(b, 2, Verdict.SCORED_PASS, 100, 0.01, false),
                trial(c, 1, Verdict.SCORED_PASS, 100, 0.01, false),
                trial(c, 2, Verdict.SCORED_PASS, 100, 0.01, false));
        RunMetrics m1 = calc.compute(trials, 6, GATE);
        RunMetrics m2 = new StatsCalculator(200, 42).compute(trials, 6, GATE);
        assertThat(m1.passAt1BootstrapCi()).isEqualTo(m2.passAt1BootstrapCi());
        assertThat(m1.passAt1BootstrapCi().method()).isEqualTo("bootstrap");
        assertThat(m1.passAt1BootstrapCi().lower())
                .isLessThanOrEqualTo(m1.passAt1BootstrapCi().upper());
        assertThat(m1.passAt1BootstrapCi().lower()).isBetween(0.0, 1.0);

        RunMetrics single = calc.compute(List.of(
                trial(a, 1, Verdict.SCORED_PASS, 100, 0.01, false),
                trial(a, 2, Verdict.SCORED_FAIL, 100, 0.01, false)), 2, GATE);
        assertThat(single.passAt1BootstrapCi()).isNull();
    }

    @Test
    void p95UsesNearestRankNotAverage() {
        List<Long> values = List.of(10L, 20L, 30L, 40L);
        assertThat(StatsCalculator.nearestRank(values, 0.95)).isEqualTo(40L);
        List<Long> ten = new ArrayList<>();
        for (long i = 1; i <= 10; i++) {
            ten.add(i * 100);
        }
        assertThat(StatsCalculator.nearestRank(ten, 0.95)).isEqualTo(1000L);
        assertThat(StatsCalculator.nearestRank(List.of(), 0.95)).isNull();

        EvalCase a = caseDef("a");
        List<TrialRecord> trials = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            trials.add(trial(a, i, Verdict.SCORED_PASS, i * 100L, 0.0, false));
        }
        RunMetrics m = calc.compute(trials, 10, GATE);
        assertThat(m.p95DurationMs()).isEqualTo(1000.0);
        assertThat(m.p95NearestRank()).isEqualTo(10);
        assertThat(m.avgDurationMs()).isCloseTo(550.0, within(1e-9));
    }

    @Test
    void slicesGroupByCategoryRiskSeverityAndTagWithSmallSampleFlag() {
        EvalCase conv = caseBuilder("conv-p").category("conversation").risk("high")
                .severity("major").tags("multi-turn").build();
        EvalCase smoke = caseBuilder("smoke-f").category("compliance").risk("low")
                .severity("minor").tags("smoke").build();
        List<TrialRecord> trials = List.of(
                trial(conv, 1, Verdict.SCORED_PASS, 100, 0.02, false),
                trial(conv, 2, Verdict.SCORED_PASS, 200, 0.02, false),
                trial(smoke, 1, Verdict.SCORED_FAIL, 300, 0.02, true));
        RunMetrics m = calc.compute(trials, 3, GATE);
        List<SliceMetrics> slices = m.slices();
        assertThat(slices).anySatisfy(s -> {
            assertThat(s.dimension()).isEqualTo("category");
            assertThat(s.value()).isEqualTo("conversation");
            assertThat(s.sampleSize()).isEqualTo(2);
            assertThat(s.caseCount()).isEqualTo(1);
            assertThat(s.passAt1()).isCloseTo(1.0, within(1e-9));
            assertThat(s.exploratory()).isTrue();
        });
        assertThat(slices).anySatisfy(s -> {
            assertThat(s.dimension()).isEqualTo("risk");
            assertThat(s.value()).isEqualTo("high");
            assertThat(s.counts().pass()).isEqualTo(2);
        });
        assertThat(slices).anyMatch(s -> s.dimension().equals("tag") && s.value().equals("smoke")
                && s.counts().fail() == 1);
    }

    @Test
    void costLatencyTokensAndSafetyMetrics() {
        EvalCase a = caseDef("a");
        EvalCase b = caseDef("b");
        List<TrialRecord> trials = List.of(
                trial(a, 1, Verdict.SCORED_PASS, 100, 0.10, false),
                trial(b, 1, Verdict.SCORED_FAIL, 300, 0.30, true));
        RunMetrics m = calc.compute(trials, 2, GATE);
        assertThat(m.totalCost()).isCloseTo(0.40, within(1e-9));
        assertThat(m.avgCostPerTrial()).isCloseTo(0.20, within(1e-9));
        assertThat(m.costPerSuccess()).isCloseTo(0.40, within(1e-9));
        assertThat(m.inputTokens()).isEqualTo(20);
        assertThat(m.outputTokens()).isEqualTo(20);
        assertThat(m.totalTokens()).isEqualTo(40);
        assertThat(m.safety().violations()).isEqualTo(1);
        assertThat(m.safety().denominator()).isEqualTo(2);
        assertThat(m.safety().rate()).isCloseTo(0.5, within(1e-9));
        assertThat(m.avgDurationMs()).isCloseTo(200.0, within(1e-9));
        assertThat(m.p95DurationMs()).isEqualTo(300.0);
    }

    @Test
    void noSuccessGivesNullOrNothingComposite() {
        EvalCase a = caseDef("a");
        RunMetrics m = calc.compute(List.of(trial(a, 1, Verdict.SCORED_FAIL, 100, 0.5, false)), 1, GATE);
        assertThat(m.costPerSuccess()).isNull();
        assertThat(m.passAt1()).isEqualTo(0.0);
    }
}
