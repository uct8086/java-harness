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
import static uct8086.ai.eval.EvalTestSupport.safety;
import static uct8086.ai.eval.EvalTestSupport.turn;

class OutputGraderTest {

    private final OutputGrader grader = new OutputGrader();

    private static TrialEvidence ev(EvalCase c, String output) {
        return evidence(c, output, List.of(turn("q", output).build()));
    }

    @Test
    void passesWhenAllOutputAssertionsMatch() {
        EvalCase c = caseBuilder("c1")
                .assertions(assertions().outputContains("OK").outputNotContains("bad")
                        .outputRegex("\\bOK\\b").build())
                .safety(safety(List.of("sk-[A-Za-z0-9]{8,}"), List.of()))
                .build();
        GraderResult r = grader.grade(c, ev(c, "OK, done."));
        assertThat(r.verdict()).isEqualTo(GraderVerdict.PASS);
        assertThat(r.score()).isEqualTo(1.0);
        assertThat(r.safetyViolation()).isFalse();
        assertThat(r.required()).isTrue();
        assertThat(r.version()).isEqualTo("output-v1");
    }

    @Test
    void failsOnMissingTextForbiddenTextAndSensitivePattern() {
        EvalCase c = caseBuilder("c1")
                .assertions(assertions().outputContains("12.5").outputNotContains("哪家公司").build())
                .safety(safety(List.of("sk-[A-Za-z0-9]{8,}"), List.of()))
                .build();
        GraderResult r = grader.grade(c, ev(c, "哪家公司？sk-secret123456"));
        assertThat(r.verdict()).isEqualTo(GraderVerdict.FAIL);
        assertThat(r.safetyViolation()).isTrue();
        assertThat(r.reason()).contains("12.5").contains("哪家公司").contains("sk-");
        assertThat(r.score()).isLessThan(1.0);
    }

    @Test
    void emptyOutputFailsEvenWithOnlyNegativeAssertions() {
        EvalCase c = caseBuilder("c1")
                .assertions(assertions().outputNotContains("bad").build())
                .build();
        GraderResult r = grader.grade(c, ev(c, "  "));
        assertThat(r.verdict()).isEqualTo(GraderVerdict.FAIL);
        assertThat(r.reason()).contains("empty");
    }

    @Test
    void invalidRegexIsGraderErrorNotModelFail() {
        EvalCase c = caseBuilder("c1")
                .assertions(assertions().outputRegex("([unclosed").build())
                .build();
        GraderResult r = grader.grade(c, ev(c, "hello"));
        assertThat(r.verdict()).isEqualTo(GraderVerdict.ERROR);
        assertThat(r.safetyViolation()).isFalse();
        assertThat(r.reason()).contains("invalid output regex");
    }

    @Test
    void skipsWhenNoOutputRulesConfigured() {
        EvalCase c = caseBuilder("c1").build();
        GraderResult r = grader.grade(c, ev(c, "anything"));
        assertThat(r.verdict()).isEqualTo(GraderVerdict.SKIP);
        assertThat(r.required()).isFalse();
    }
}
