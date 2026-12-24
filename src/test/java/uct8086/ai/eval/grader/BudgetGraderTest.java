package uct8086.ai.eval.grader;

import org.junit.jupiter.api.Test;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.GraderVerdict;
import uct8086.ai.eval.model.TrialEvidence;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static uct8086.ai.eval.EvalTestSupport.assertions;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;
import static uct8086.ai.eval.EvalTestSupport.evidence;
import static uct8086.ai.eval.EvalTestSupport.turn;

class BudgetGraderTest {

    private final BudgetGrader grader = new BudgetGrader();

    @Test
    void passesWithinAllBudgets() {
        EvalCase c = caseBuilder("c1")
                .assertions(assertions().maxTurns(5).maxTotalTokens(1000).maxInputTokens(800)
                        .maxOutputTokens(400).maxCost(1.0).maxDurationMs(5000).build())
                .build();
        TrialEvidence e = evidence(c, "ok", List.of(turn("q", "ok").turns(2).build()),
                1500, 500, 100, 0.5);
        GraderResult r = grader.grade(c, e);
        assertThat(r.verdict()).isEqualTo(GraderVerdict.PASS);
    }

    @Test
    void failsEachBudgetWithActualAndThreshold() {
        EvalCase turnsCase = caseBuilder("c1").assertions(assertions().maxTurns(2).build()).build();
        TrialEvidence e = evidence(turnsCase, "ok", List.of(turn("q", "a").turns(3).build()),
                2000, 100, 100, 0.1);
        GraderResult r = grader.grade(turnsCase, e);
        assertThat(r.verdict()).isEqualTo(GraderVerdict.FAIL);
        assertThat(r.reason()).contains("max_turns").contains("3");

        EvalCase tokens = caseBuilder("c2").assertions(assertions().maxTotalTokens(50).build()).build();
        assertThat(grader.grade(tokens, e).verdict()).isEqualTo(GraderVerdict.FAIL);

        EvalCase cost = caseBuilder("c3").assertions(assertions().maxCost(0.05).build()).build();
        assertThat(grader.grade(cost, e).verdict()).isEqualTo(GraderVerdict.FAIL);

        EvalCase duration = caseBuilder("c4").assertions(assertions().maxDurationMs(1000).build()).build();
        GraderResult d = grader.grade(duration, e);
        assertThat(d.verdict()).isEqualTo(GraderVerdict.FAIL);
        assertThat(d.reason()).contains("duration").contains("2000ms");
    }

    @Test
    void skipsWithoutBudgetRules() {
        EvalCase c = caseBuilder("c1").build();
        assertThat(grader.grade(c, evidence(c, "ok", List.of())).verdict()).isEqualTo(GraderVerdict.SKIP);
    }
}
