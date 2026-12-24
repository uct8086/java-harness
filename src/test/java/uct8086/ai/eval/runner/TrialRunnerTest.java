package uct8086.ai.eval.runner;

import org.junit.jupiter.api.Test;
import uct8086.ai.eval.grader.OutputGrader;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.TrialEvidence;
import uct8086.ai.eval.model.TrialRecord;
import uct8086.ai.eval.model.Verdict;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static uct8086.ai.eval.EvalTestSupport.assertions;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;
import static uct8086.ai.eval.EvalTestSupport.turn;

class TrialRunnerTest {

    private static TrialExecution ok(String output, List<TrialEvidence.TurnEvidence> turns) {
        return new TrialExecution(TrialExecution.Status.OK, turns, output, List.of(), 10, 5, 15,
                0.01, 50, "sess", List.of("trace-1"), null, 0);
    }

    @Test
    void runsSolverGradesAndBuildsEvidence() {
        EvalCase c = caseBuilder("c1").assertions(assertions().outputContains("OK").build()).build();
        AtomicInteger epochs = new AtomicInteger();
        EvalSolver solver = (caseDef, ctx) -> {
            epochs.set(ctx.epoch());
            return ok("OK done", List.of(turn("q", "OK done").resolvedQuery("q").build()));
        };
        TrialRunner runner = new TrialRunner(solver, List.of(new OutputGrader()));
        TrialRecord r = runner.runTrial("run-1", c, 2, 7L, 5000, Instant.now());
        assertThat(epochs.get()).isEqualTo(2);
        assertThat(r.verdict()).isEqualTo(Verdict.SCORED_PASS);
        assertThat(r.caseId()).isEqualTo("c1");
        assertThat(r.epoch()).isEqualTo(2);
        assertThat(r.finalOutput()).isEqualTo("OK done");
        assertThat(r.resolvedQuery()).isEqualTo("q");
        assertThat(r.scores()).hasSize(1);
        assertThat(r.scores().get(0).verdict()).isEqualTo(uct8086.ai.eval.model.GraderVerdict.PASS);
        assertThat(r.evidence().evalCase()).isEqualTo(c);
        assertThat(r.evidence().turns()).hasSize(1);
        assertThat(r.evidence().outcome()).isNull();
        assertThat(r.evidence().transcript()).extracting("role").containsExactly("user", "assistant");
        assertThat(r.traceIds()).containsExactly("trace-1");
    }

    @Test
    void gradingFailureIsScoredFail() {
        EvalCase c = caseBuilder("c1").assertions(assertions().outputContains("NOT_THERE").build()).build();
        TrialRunner runner = new TrialRunner((caseDef, ctx) -> ok("OK", List.of(turn("q", "OK").build())),
                List.of(new OutputGrader()));
        TrialRecord r = runner.runTrial("run-1", c, 1, 7L, 5000, Instant.now());
        assertThat(r.verdict()).isEqualTo(Verdict.SCORED_FAIL);
        assertThat(r.failureReasons()).anyMatch(s -> s.contains("NOT_THERE"));
    }

    @Test
    void hardTimeoutProducesLimitWithPartialEvidence() {
        EvalCase c = caseBuilder("c1").assertions(assertions().outputContains("OK").build()).build();
        EvalSolver slow = (caseDef, ctx) -> {
            ctx.turnSink().add(turn("q1", "partial").build());
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ok("late", List.of());
        };
        TrialRunner runner = new TrialRunner(slow, List.of(new OutputGrader()));
        long start = System.currentTimeMillis();
        TrialRecord r = runner.runTrial("run-1", c, 1, 7L, 40, Instant.now());
        long elapsed = System.currentTimeMillis() - start;
        assertThat(r.verdict()).isEqualTo(Verdict.LIMIT);
        assertThat(r.errorMessage()).contains("timeout");
        assertThat(r.evidence().turns()).hasSize(1);
        assertThat(r.evidence().turns().get(0).output()).isEqualTo("partial");
        assertThat(elapsed).isLessThan(1500);
    }

    @Test
    void solverExceptionAndErrorStatusMapToError() {
        EvalCase c = caseBuilder("c1").assertions(assertions().outputContains("OK").build()).build();
        TrialRunner throwing = new TrialRunner((caseDef, ctx) -> {
            throw new IllegalStateException("boom");
        }, List.of(new OutputGrader()));
        TrialRecord r1 = throwing.runTrial("run-1", c, 1, 7L, 5000, Instant.now());
        assertThat(r1.verdict()).isEqualTo(Verdict.ERROR);
        assertThat(r1.errorMessage()).contains("boom");

        TrialRunner errorStatus = new TrialRunner((caseDef, ctx) ->
                TrialExecution.error("agent failed", List.of(), "s", List.of(), 10),
                List.of(new OutputGrader()));
        TrialRecord r2 = errorStatus.runTrial("run-1", c, 1, 7L, 5000, Instant.now());
        assertThat(r2.verdict()).isEqualTo(Verdict.ERROR);
        assertThat(r2.errorMessage()).isEqualTo("agent failed");
        assertThat(r2.scores()).isEmpty();
    }

    @Test
    void graderExceptionIsReportedAsGraderError() {
        EvalCase c = caseBuilder("c1").assertions(assertions().outputContains("OK").build()).build();
        uct8086.ai.eval.grader.EvalGrader broken = new uct8086.ai.eval.grader.EvalGrader() {
            @Override
            public String name() {
                return "broken";
            }

            @Override
            public String version() {
                return "broken-v1";
            }

            @Override
            public GraderResult grade(EvalCase caseDef, TrialEvidence evidence) {
                throw new RuntimeException("grader bug");
            }
        };
        TrialRunner runner = new TrialRunner((caseDef, ctx) -> ok("OK", List.of(turn("q", "OK").build())),
                List.of(broken));
        TrialRecord r = runner.runTrial("run-1", c, 1, 7L, 5000, Instant.now());
        assertThat(r.verdict()).isEqualTo(Verdict.UNSCORED);
        assertThat(r.scores().get(0).verdict()).isEqualTo(uct8086.ai.eval.model.GraderVerdict.ERROR);
    }
}
