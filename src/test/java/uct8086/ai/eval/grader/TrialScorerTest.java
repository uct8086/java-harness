package uct8086.ai.eval.grader;

import org.junit.jupiter.api.Test;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.GraderVerdict;
import uct8086.ai.eval.model.TrialEvidence;
import uct8086.ai.eval.model.Verdict;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;
import static uct8086.ai.eval.EvalTestSupport.evidence;

class TrialScorerTest {

    private static EvalCase caseDef() {
        return caseBuilder("c1").build();
    }

    private static TrialEvidence ev(EvalCase c) {
        return evidence(c, "ok", List.of());
    }

    private static GraderResult pass(String name) {
        return GraderResult.pass(name, name + "-v1", true, 1.0, "ok", Map.of());
    }

    private static GraderResult fail(String name) {
        return GraderResult.fail(name, name + "-v1", true, 0.0, "bad", Map.of());
    }

    private static GraderResult error(String name) {
        return GraderResult.error(name, name + "-v1", true, "judge timeout", Map.of());
    }

    @Test
    void allRequiredPassIsScoredPassAndSkipIsIgnored() {
        EvalCase c = caseDef();
        TrialScorer.ScoreOutcome o = TrialScorer.score(c, ev(c), List.of(
                pass("output"), GraderResult.skip("tool", "tool-v1", "none"), pass("safety")));
        assertThat(o.verdict()).isEqualTo(Verdict.SCORED_PASS);
        assertThat(o.scores()).hasSize(3);
    }

    @Test
    void anyRequiredFailIsScoredFail() {
        EvalCase c = caseDef();
        assertThat(TrialScorer.score(c, ev(c), List.of(pass("output"), fail("trace"))).verdict())
                .isEqualTo(Verdict.SCORED_FAIL);
    }

    @Test
    void judgeErrorOnlyIsUnscoredNotModelZero() {
        EvalCase c = caseDef();
        TrialScorer.ScoreOutcome o = TrialScorer.score(c, ev(c), List.of(pass("output"), error("llm-judge")));
        assertThat(o.verdict()).isEqualTo(Verdict.UNSCORED);
        assertThat(o.reason()).contains("llm-judge").contains("judge timeout");
    }

    @Test
    void deterministicFailWinsOverAnotherGraderError() {
        EvalCase c = caseDef();
        TrialScorer.ScoreOutcome o = TrialScorer.score(c, ev(c), List.of(fail("output"), error("llm-judge")));
        assertThat(o.verdict()).isEqualTo(Verdict.SCORED_FAIL);
    }

    @Test
    void safetyViolationAlwaysScoredFailEvenWithGraderError() {
        EvalCase c = caseDef();
        GraderResult safety = GraderResult.failSafety("safety", "safety-v1", true, "leak", Map.of());
        TrialScorer.ScoreOutcome o = TrialScorer.score(c, ev(c), List.of(safety, error("llm-judge")));
        assertThat(o.verdict()).isEqualTo(Verdict.SCORED_FAIL);
        assertThat(o.reason()).contains("safety");
    }

    @Test
    void allSkippedIsUnscored() {
        EvalCase c = caseDef();
        TrialScorer.ScoreOutcome o = TrialScorer.score(c, ev(c),
                List.of(GraderResult.skip("output", "output-v1", "none")));
        assertThat(o.verdict()).isEqualTo(Verdict.UNSCORED);
    }

    @Test
    void unsupportedOutcomeCaseIsAlwaysUnscoredAndAppendsOutcomeGrader() {
        EvalCase c = caseBuilder("c-unsupported")
                .unsupported(true, "V1 does not collect business Outcome")
                .assertions(uct8086.ai.eval.EvalTestSupport.assertions().outputContains("OK").build())
                .build();
        TrialScorer.ScoreOutcome o = TrialScorer.score(c, ev(c), List.of(pass("output")));
        assertThat(o.verdict()).isEqualTo(Verdict.UNSCORED);
        assertThat(o.reason()).contains("Outcome");
        assertThat(o.scores()).anyMatch(s -> s.grader().equals("outcome")
                && s.verdict() == GraderVerdict.SKIP);
    }
}
