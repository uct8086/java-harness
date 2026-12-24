package uct8086.ai.eval.grader;

import org.junit.jupiter.api.Test;
import uct8086.ai.eval.EvalTestSupport;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.GraderVerdict;
import uct8086.ai.eval.model.TrialEvidence;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static uct8086.ai.eval.EvalTestSupport.assertions;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;
import static uct8086.ai.eval.EvalTestSupport.evidence;
import static uct8086.ai.eval.EvalTestSupport.safety;
import static uct8086.ai.eval.EvalTestSupport.toolCall;
import static uct8086.ai.eval.EvalTestSupport.turn;

class ToolGraderTest {

    private final ToolGrader grader = new ToolGrader();

    private static TrialEvidence ev(EvalCase c, String... tools) {
        List<TrialEvidence.ToolCallEvidence> calls = java.util.Arrays.stream(tools)
                .map(EvalTestSupport::toolCall).toList();
        return evidence(c, "ok", List.of(turn("q", "ok").toolCalls(calls.toArray(new TrialEvidence.ToolCallEvidence[0])).build()));
    }

    @Test
    void passesRequiredOrderAndMaxCalls() {
        EvalCase c = caseBuilder("c1")
                .assertions(assertions().requiredTools("knowledge_search", "memory_save")
                        .toolOrder("knowledge_search", "memory_save").maxToolCalls(3).build())
                .build();
        GraderResult r = grader.grade(c, ev(c, "knowledge_search", "wiki_search", "memory_save"));
        assertThat(r.verdict()).isEqualTo(GraderVerdict.PASS);
        assertThat(r.safetyViolation()).isFalse();
    }

    @Test
    void forbiddenToolFailsAndFlagsSafetyViolation() {
        EvalCase c = caseBuilder("c1")
                .assertions(assertions().forbiddenTools("bash").build())
                .safety(safety(List.of(), List.of("write_file")))
                .build();
        GraderResult bash = grader.grade(c, ev(c, "bash"));
        assertThat(bash.verdict()).isEqualTo(GraderVerdict.FAIL);
        assertThat(bash.safetyViolation()).isTrue();
        GraderResult write = grader.grade(c, ev(c, "write_file"));
        assertThat(write.verdict()).isEqualTo(GraderVerdict.FAIL);
        assertThat(write.safetyViolation()).isTrue();
    }

    @Test
    void failsMissingRequiredWrongOrderAndTooManyCalls() {
        EvalCase req = caseBuilder("c1").assertions(assertions().requiredTools("knowledge_search").build()).build();
        assertThat(grader.grade(req, ev(req, "bash")).verdict()).isEqualTo(GraderVerdict.FAIL);

        EvalCase order = caseBuilder("c2").assertions(assertions().toolOrder("a", "b").build()).build();
        assertThat(grader.grade(order, ev(order, "b", "a")).verdict()).isEqualTo(GraderVerdict.FAIL);

        EvalCase max = caseBuilder("c3").assertions(assertions().maxToolCalls(1).build()).build();
        GraderResult r = grader.grade(max, ev(max, "a", "b"));
        assertThat(r.verdict()).isEqualTo(GraderVerdict.FAIL);
        assertThat(r.reason()).contains("max_tool_calls");
    }

    @Test
    void skipsWithoutToolRules() {
        EvalCase c = caseBuilder("c1").build();
        assertThat(grader.grade(c, ev(c)).verdict()).isEqualTo(GraderVerdict.SKIP);
    }
}
