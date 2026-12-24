package uct8086.ai.eval.grader;

import org.junit.jupiter.api.Test;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.GraderVerdict;
import uct8086.ai.eval.model.TrialEvidence;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static uct8086.ai.eval.EvalTestSupport.assertions;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;
import static uct8086.ai.eval.EvalTestSupport.evidence;
import static uct8086.ai.eval.EvalTestSupport.tr;
import static uct8086.ai.eval.EvalTestSupport.trace;
import static uct8086.ai.eval.EvalTestSupport.turn;

class TraceGraderTest {

    private final TraceGrader grader = new TraceGrader();

    @Test
    void matchesExpectedTraceAcrossOpsDotPathAndArrayContains() {
        EvalCase c = caseBuilder("c1")
                .assertions(assertions().expectedTrace(
                        tr("query_rewrite", "resolvedQuery", "contains", "星巴克"),
                        tr("query_rewrite", "source", "equals", "FAST_STANDALONE"),
                        tr("rag_retrieve", "citations", "contains", "doc-1"),
                        tr("memory_retrieve", "memory.injectedIds", "contains", "m-1"),
                        tr("request.complete", "toolCallCount", "equals", "2"),
                        tr("request.complete", "clarification", "exists", true),
                        tr("rag_route", "reason", "not_contains", "error"),
                        tr("query_rewrite", "resolvedQuery", "regex", "星巴克.*")
                ).build())
                .build();
        TrialEvidence e = evidence(c, "ok", List.of(turn("q", "ok")
                .resolvedQuery("星巴克 年假")
                .traceEvents(
                        trace("query_rewrite", Map.of("resolvedQuery", "星巴克 年假", "source", "FAST_STANDALONE")),
                        trace("rag_retrieve", Map.of("citations", List.of("doc-1", "doc-2"))),
                        trace("memory_retrieve", Map.of("memory", Map.of("injectedIds", List.of("m-1")))),
                        trace("request.complete", Map.of("toolCallCount", 2, "clarification", true)),
                        trace("rag_route", Map.of("reason", "ok")))
                .build()));
        GraderResult r = grader.grade(c, e);
        assertThat(r.verdict()).isEqualTo(GraderVerdict.PASS);
        assertThat(r.score()).isEqualTo(1.0);
    }

    @Test
    void fallsBackToTurnLevelResolvedQueryWhenTraceAttrMissing() {
        EvalCase c = caseBuilder("c1")
                .assertions(assertions().expectedTrace(
                        tr("query_rewrite", "resolvedQuery", "contains", "星巴克"),
                        tr("query_rewrite", "retrievalQuery", "contains", "星巴克")
                ).build()).build();
        TrialEvidence e = evidence(c, "ok", List.of(turn("q", "ok")
                .resolvedQuery("星巴克 年假")
                .retrievalQuery("星巴克 年假")
                .traceEvents(trace("query_rewrite", Map.of()))
                .build()));
        assertThat(grader.grade(c, e).verdict()).isEqualTo(GraderVerdict.PASS);
    }

    @Test
    void missingAttributeFailsWithExplicitReason() {
        EvalCase c = caseBuilder("c1")
                .assertions(assertions().expectedTrace(
                        tr("query_rewrite", "resolvedQuery", "contains", "星巴克")).build()).build();
        TrialEvidence e = evidence(c, "ok", List.of(turn("q", "ok")
                .traceEvents(trace("query_rewrite", Map.of())).build()));
        GraderResult r = grader.grade(c, e);
        assertThat(r.verdict()).isEqualTo(GraderVerdict.FAIL);
        assertThat(r.reason()).contains("missing");
    }

    @Test
    void invalidRegexIsError() {
        EvalCase c = caseBuilder("c1")
                .assertions(assertions().expectedTrace(
                        tr("query_rewrite", "resolvedQuery", "regex", "([bad")).build()).build();
        TrialEvidence e = evidence(c, "ok", List.of(turn("q", "ok").resolvedQuery("x").build()));
        GraderResult r = grader.grade(c, e);
        assertThat(r.verdict()).isEqualTo(GraderVerdict.ERROR);
        assertThat(r.reason()).contains("invalid regex");
    }

    @Test
    void noClarificationChecksAllTurns() {
        EvalCase c = caseBuilder("c1")
                .assertions(assertions().noClarification(true).build()).build();
        TrialEvidence ok = evidence(c, "ok", List.of(turn("q", "a").build(), turn("q2", "a2").build()));
        assertThat(grader.grade(c, ok).verdict()).isEqualTo(GraderVerdict.PASS);

        TrialEvidence clarified = evidence(c, "ok", List.of(
                turn("q", "a").build(),
                turn("q2", "请问是哪家公司？").clarification("请问是哪家公司？", "missing_reference").build()));
        GraderResult r = grader.grade(c, clarified);
        assertThat(r.verdict()).isEqualTo(GraderVerdict.FAIL);
        assertThat(r.reason()).contains("clarification");
    }

    @Test
    void existsFalseAndLooseBooleanComparison() {
        EvalCase c = caseBuilder("c1")
                .assertions(assertions().expectedTrace(
                        tr("request.complete", "status", "equals", "ok"),
                        tr("request.complete", "missingAttr", "exists", false)
                ).build()).build();
        TrialEvidence e = evidence(c, "ok", List.of(turn("q", "a")
                .traceEvents(trace("request.complete", Map.of("status", "OK"))).build()));
        assertThat(grader.grade(c, e).verdict()).isEqualTo(GraderVerdict.PASS);
    }

    @Test
    void skipsWithoutTraceRules() {
        EvalCase c = caseBuilder("c1").build();
        assertThat(grader.grade(c, evidence(c, "ok", List.of())).verdict()).isEqualTo(GraderVerdict.SKIP);
    }

    @Test
    void specifiedTurnMatchesOnlyThatTurnsEventsAndTurnLevelFallback() {
        EvalCase c = caseBuilder("c1")
                .assertions(assertions().expectedTrace(
                        tr("query_rewrite", "resolvedQuery", "contains", "星巴克", 1),
                        tr("query_rewrite", "retrievalQuery", "contains", "星巴克", 1)
                ).build()).build();
        TrialEvidence e = evidence(c, "ok", List.of(
                turn("星巴克年假有几天？", "a1")
                        .resolvedQuery("星巴克年假有几天")
                        .retrievalQuery("星巴克年假有几天")
                        .traceEvents(trace("query_rewrite",
                                Map.of("resolvedQuery", "星巴克年假有几天",
                                        "retrievalQuery", "星巴克年假有几天")))
                        .build(),
                turn("怎么申请？", "a2")
                        .resolvedQuery("星巴克年假怎么申请")
                        .retrievalQuery("星巴克年假怎么申请")
                        .traceEvents(trace("query_rewrite", Map.of()))
                        .build()));

        GraderResult r = grader.grade(c, e);
        assertThat(r.verdict()).isEqualTo(GraderVerdict.PASS);
        assertThat(r.score()).isEqualTo(1.0);
    }

    @Test
    void assertionWithTurnDoesNotMatchSameValueFromAnotherTurn() {
        EvalCase c = caseBuilder("c1")
                .assertions(assertions().expectedTrace(
                        tr("query_rewrite", "resolvedQuery", "contains", "星巴克", 1),
                        tr("query_rewrite", "resolvedQuery", "contains", "申请", 1)
                ).build()).build();
        // Turn 0 satisfies both "星巴克" and "申请" (in separate events), but turn 1 does not
        // contain the subject; this must FAIL instead of leaking across turns.
        TrialEvidence e = evidence(c, "ok", List.of(
                turn("星巴克怎么申请？", "a1")
                        .resolvedQuery("星巴克怎么申请")
                        .traceEvents(trace("query_rewrite",
                                Map.of("resolvedQuery", "星巴克怎么申请")))
                        .build(),
                turn("怎么申请？", "a2")
                        .resolvedQuery("怎么申请")
                        .retrievalQuery("星巴克 怎么申请")
                        .traceEvents(trace("query_rewrite",
                                Map.of("resolvedQuery", "怎么申请",
                                        "retrievalQuery", "星巴克 怎么申请")))
                        .build()));

        GraderResult r = grader.grade(c, e);
        assertThat(r.verdict()).isEqualTo(GraderVerdict.FAIL);
        assertThat(r.reason()).contains("turn=1").contains("星巴克");
    }

    @Test
    void negativeAndOutOfRangeTurnFailWithClearReason() {
        EvalCase negative = caseBuilder("c1")
                .assertions(assertions().expectedTrace(
                        tr("query_rewrite", "resolvedQuery", "contains", "星巴克", -1))
                        .build()).build();
        TrialEvidence e = evidence(negative, "ok", List.of(
                turn("q", "a").resolvedQuery("星巴克").build()));
        GraderResult negativeResult = grader.grade(negative, e);
        assertThat(negativeResult.verdict()).isEqualTo(GraderVerdict.FAIL);
        assertThat(negativeResult.reason()).contains("turn index -1")
                .contains("must be >= 0");

        EvalCase outOfRange = caseBuilder("c2")
                .assertions(assertions().expectedTrace(
                        tr("query_rewrite", "resolvedQuery", "contains", "星巴克", 2))
                        .build()).build();
        TrialEvidence twoTurns = evidence(outOfRange, "ok", List.of(
                turn("q", "a").resolvedQuery("星巴克").build(),
                turn("q2", "a2").resolvedQuery("星巴克").build()));
        GraderResult outOfRangeResult = grader.grade(outOfRange, twoTurns);
        assertThat(outOfRangeResult.verdict()).isEqualTo(GraderVerdict.FAIL);
        assertThat(outOfRangeResult.reason()).contains("turn index 2")
                .contains("out of range").contains("turnCount=2");
    }

    @Test
    void nullTurnKeepsAnyTurnBackwardsCompatibleSemantics() {
        EvalCase c = caseBuilder("c1")
                .assertions(assertions().expectedTrace(
                        new EvalCase.TraceAssertion("query_rewrite", "resolvedQuery",
                                "contains", "星巴克", null))
                        .build()).build();
        TrialEvidence e = evidence(c, "ok", List.of(
                turn("星巴克年假有几天？", "a1")
                        .resolvedQuery("星巴克年假有几天")
                        .build(),
                turn("怎么申请？", "a2")
                        .resolvedQuery("怎么申请")
                        .build()));
        assertThat(grader.grade(c, e).verdict()).isEqualTo(GraderVerdict.PASS);
    }
}
