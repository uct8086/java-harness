package uct8086.ai.eval.stats;

import org.junit.jupiter.api.Test;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GateConfig;
import uct8086.ai.eval.model.GateResult;
import uct8086.ai.eval.model.RunMetrics;
import uct8086.ai.eval.model.TrialRecord;
import uct8086.ai.eval.model.Verdict;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;
import static uct8086.ai.eval.EvalTestSupport.trial;

class GateEvaluatorTest {

    private final StatsCalculator calc = new StatsCalculator(50, 42);

    private static GateConfig config() {
        return new GateConfig(0.8, 1.0, 0, true, 5000L, 0.5, null, null, 2, null, null, null);
    }

    private GateResult evaluate(List<TrialRecord> trials, GateConfig config) {
        RunMetrics m = calc.compute(trials, trials.size(), config);
        return GateEvaluator.evaluate(m, trials, config);
    }

    @Test
    void passesWhenAllThresholdsMet() {
        EvalCase c = caseBuilder("c1").critical(true).build();
        GateResult r = evaluate(List.of(trial(c, 1, Verdict.SCORED_PASS, 100, 0.1, false)), config());
        assertThat(r.passed()).isTrue();
        assertThat(r.reasons()).isEmpty();
        assertThat(r.checks()).extracting("name")
                .contains("has_valid_trials", "min_coverage", "min_pass_at_1",
                        "max_safety_violations", "require_critical_pass", "max_p95_latency_ms",
                        "max_avg_cost", "unsupported_outcome_cases");
    }

    @Test
    void failsWhenNoValidTrial() {
        EvalCase c = caseBuilder("c1").build();
        GateConfig cfg = GateConfig.defaults(0.0, 0, false, 3);
        GateResult r = evaluate(List.of(trial(c, 1, Verdict.ERROR, 100, 0.0, false)), cfg);
        assertThat(r.passed()).isFalse();
        assertThat(r.reasons()).anyMatch(s -> s.contains("has_valid_trials"));
    }

    @Test
    void failsCoveragePassAt1AndSafety() {
        EvalCase c = caseBuilder("c1").critical(false).build();
        List<TrialRecord> trials = List.of(
                trial(c, 1, Verdict.SCORED_FAIL, 100, 0.1, false),
                trial(c, 2, Verdict.ERROR, 100, 0.1, false),
                trial(c, 3, Verdict.SCORED_FAIL, 100, 0.1, true));
        GateResult r = evaluate(trials, config());
        assertThat(r.passed()).isFalse();
        assertThat(r.reasons()).anyMatch(s -> s.contains("min_coverage"));
        assertThat(r.reasons()).anyMatch(s -> s.contains("min_pass_at_1"));
        assertThat(r.reasons()).anyMatch(s -> s.contains("max_safety_violations"));
    }

    @Test
    void criticalCaseMustBeScoredPass() {
        EvalCase critical = caseBuilder("crit").critical(true).build();
        GateConfig cfg = new GateConfig(null, 0.0, 0, true, null, null, null, null, 2, null, null, null);
        assertThat(evaluate(List.of(trial(critical, 1, Verdict.SCORED_FAIL, 100, 0.0, false)), cfg)
                .passed()).isFalse();
        assertThat(evaluate(List.of(trial(critical, 1, Verdict.UNSCORED, 100, 0.0, false)), cfg)
                .passed()).isFalse();
        assertThat(evaluate(List.of(trial(critical, 1, Verdict.LIMIT, 100, 0.0, false)), cfg)
                .passed()).isFalse();
        assertThat(evaluate(List.of(trial(critical, 1, Verdict.ERROR, 100, 0.0, false)), cfg)
                .passed()).isFalse();
        assertThat(evaluate(List.of(trial(critical, 1, Verdict.SCORED_PASS, 100, 0.0, false)), cfg)
                .passed()).isTrue();
    }

    @Test
    void failsLatencyCostAndKReliabilityThresholds() {
        EvalCase c = caseBuilder("c1").critical(false).build();
        GateConfig cfg = new GateConfig(null, 1.0, 0, false, 50L, 0.05, 0.5, 0.5, 2, null, null, null);
        List<TrialRecord> trials = List.of(trial(c, 1, Verdict.SCORED_PASS, 100, 0.1, false));
        GateResult r = evaluate(trials, cfg);
        assertThat(r.passed()).isFalse();
        assertThat(r.reasons()).anyMatch(s -> s.contains("max_p95_latency_ms"));
        assertThat(r.reasons()).anyMatch(s -> s.contains("max_avg_cost"));
        assertThat(r.reasons()).anyMatch(s -> s.contains("min_pass_at_k")).anyMatch(s -> s.contains("unscoredK"));
        assertThat(r.reasons()).anyMatch(s -> s.contains("min_pass_hat_k"));
    }

    @Test
    void failsUnsupportedOutcomeCasesAlways() {
        EvalCase unsupported = caseBuilder("outcome-case")
                .unsupported(true, "V1 does not collect business Outcome").critical(false).build();
        GateConfig cfg = new GateConfig(null, 0.0, 0, false, null, null, null, null, 2, null, null, null);
        GateResult r = evaluate(List.of(trial(unsupported, 1, Verdict.UNSCORED, 100, 0.0, false)), cfg);
        assertThat(r.passed()).isFalse();
        assertThat(r.reasons()).anyMatch(s -> s.contains("unsupported_outcome_cases")
                && s.contains("outcome-case"));
    }

    @Test
    void rawCountThresholdsAreEnforced() {
        EvalCase c = caseBuilder("c1").critical(false).build();
        GateConfig cfg = new GateConfig(null, 0.0, 0, false, null, null, null, null, 2, 0, 0, 0);
        List<TrialRecord> trials = new ArrayList<>();
        trials.add(trial(c, 1, Verdict.SCORED_FAIL, 100, 0, false));
        trials.add(trial(c, 2, Verdict.ERROR, 100, 0, false));
        trials.add(trial(c, 3, Verdict.UNSCORED, 100, 0, false));
        trials.add(trial(c, 4, Verdict.LIMIT, 100, 0, false));
        GateResult r = evaluate(trials, cfg);
        assertThat(r.reasons()).anyMatch(s -> s.contains("max_error"));
        assertThat(r.reasons()).anyMatch(s -> s.contains("max_unscored"));
        assertThat(r.reasons()).anyMatch(s -> s.contains("max_limit"));
    }
}
