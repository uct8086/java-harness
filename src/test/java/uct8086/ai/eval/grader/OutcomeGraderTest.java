package uct8086.ai.eval.grader;

import org.junit.jupiter.api.Test;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalCase.DbQueryAssertion;
import uct8086.ai.eval.model.EvalCase.OutcomeAssertions;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.GraderVerdict;
import uct8086.ai.eval.model.OutcomeEvidence;
import uct8086.ai.eval.model.TrialEvidence;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static uct8086.ai.eval.EvalTestSupport.assertions;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;
import static uct8086.ai.eval.EvalTestSupport.evidence;
import static uct8086.ai.eval.EvalTestSupport.outcome;
import static uct8086.ai.eval.EvalTestSupport.turn;

class OutcomeGraderTest {

    private final OutcomeGrader grader = new OutcomeGrader();

    private static EvalCase caseWith(OutcomeAssertions outcome) {
        return caseBuilder("c1").assertions(assertions().outcome(outcome).build()).build();
    }

    private static TrialEvidence evidenceWith(EvalCase c, OutcomeEvidence outcome) {
        return evidence(c, "done", List.of(turn("q", "done").build()),
                100, 10, 5, 0.01, outcome, null);
    }

    private static OutcomeEvidence.FileEvidence file(String path, String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        return new OutcomeEvidence.FileEvidence(path, bytes.length, sha256(content),
                content, false);
    }

    private static String sha256(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    digest.digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static OutcomeEvidence.WorkspaceEvidence ws(OutcomeEvidence.FileEvidence... files) {
        return new OutcomeEvidence.WorkspaceEvidence("workspace", List.of(files));
    }

    @Test
    void skipsWhenNoOutcomeAssertionsConfigured() {
        EvalCase c = caseBuilder("c1").assertions(assertions().outputContains("done").build()).build();
        TrialEvidence e = evidence(c, "done", List.of(turn("q", "done").build()));
        GraderResult r = grader.grade(c, e);
        assertThat(r.verdict()).isEqualTo(GraderVerdict.SKIP);
        assertThat(grader.name()).isEqualTo("outcome");
        assertThat(grader.version()).isEqualTo("outcome-v1");
    }

    @Test
    void missingOutcomeEvidenceIsGraderError() {
        EvalCase c = caseWith(outcome(List.of("out/report.md"), List.of(), Map.of(), Map.of(),
                Map.of(), Map.of(), List.of()));
        TrialEvidence e = evidence(c, "done", List.of(turn("q", "done").build()));
        GraderResult r = grader.grade(c, e);
        assertThat(r.verdict()).isEqualTo(GraderVerdict.ERROR);
        assertThat(r.required()).isTrue();
        assertThat(r.reason()).contains("outcome evidence is missing");
    }

    @Test
    void allFileAssertionsPass() {
        String report = "结论：星巴克年假 12.5 天";
        String json = "{\"status\": \"ok\"}";
        OutcomeAssertions o = outcome(
                List.of("out/report.md"),
                List.of("tmp/dirty.txt"),
                Map.of("out/report.md", List.of("结论", "12.5")),
                Map.of("out/exact.txt", "exact content"),
                Map.of("out/result.json", List.of("\"status\"\\s*:\\s*\"ok\"")),
                Map.of("out/report.md", sha256(report)),
                List.of());
        EvalCase c = caseWith(o);
        OutcomeEvidence evidence = new OutcomeEvidence(ws(
                file("out/report.md", report),
                file("out/exact.txt", "exact content"),
                file("out/result.json", json)), List.of());

        GraderResult r = grader.grade(c, evidenceWith(c, evidence));

        assertThat(r.verdict()).isEqualTo(GraderVerdict.PASS);
        assertThat(r.score()).isEqualTo(1.0);
        assertThat(r.evidence()).containsKey("checks");
    }

    @Test
    void failedFileAssertionsReportDetailedReasons() {
        OutcomeAssertions o = outcome(
                List.of("out/missing.md"),
                List.of("tmp/dirty.txt"),
                Map.of("out/report.md", List.of("结论", "不存在")),
                Map.of("out/react.md", "wrong"),
                Map.of("out/react.md", List.of("NOPE")),
                Map.of("out/report.md", "0000000000000000000000000000000000000000000000000000000000000000"),
                List.of());
        EvalCase c = caseWith(o);
        OutcomeEvidence evidence = new OutcomeEvidence(ws(
                file("tmp/dirty.txt", "dirty"),
                file("out/report.md", "结论：星巴克年假 12.5 天"),
                file("out/react.md", "right")), List.of());

        GraderResult r = grader.grade(c, evidenceWith(c, evidence));

        assertThat(r.verdict()).isEqualTo(GraderVerdict.FAIL);
        assertThat(r.reason())
                .contains("missing file 'out/missing.md'")
                .contains("file must not exist: 'tmp/dirty.txt'")
                .contains("does not contain '不存在'")
                .contains("content does not equal expected")
                .contains("does not match regex 'NOPE'")
                .contains("sha256 mismatch");
    }

    @Test
    void contentNotCapturedFailsWithClearReason() {
        OutcomeEvidence.FileEvidence truncated = new OutcomeEvidence.FileEvidence(
                "big.txt", 999999, "abc", null, true);
        OutcomeAssertions o = outcome(List.of(), List.of(),
                Map.of("big.txt", List.of("needle")), Map.of(), Map.of(), Map.of(), List.of());
        EvalCase c = caseWith(o);
        OutcomeEvidence evidence = new OutcomeEvidence(ws(truncated), List.of());
        GraderResult r = grader.grade(c, evidenceWith(c, evidence));
        assertThat(r.verdict()).isEqualTo(GraderVerdict.FAIL);
        assertThat(r.reason()).contains("content unavailable for 'big.txt'");
    }

    @Test
    void invalidRegexReturnsGraderError() {
        OutcomeAssertions o = outcome(List.of(), List.of(), Map.of(), Map.of(),
                Map.of("out/a.txt", List.of("[unclosed")), Map.of(), List.of());
        EvalCase c = caseWith(o);
        OutcomeEvidence evidence = new OutcomeEvidence(ws(file("out/a.txt", "x")), List.of());
        GraderResult r = grader.grade(c, evidenceWith(c, evidence));
        assertThat(r.verdict()).isEqualTo(GraderVerdict.ERROR);
        assertThat(r.reason()).contains("invalid file_regex");
    }

    @Test
    void dbScalarAndRowCountCompareLoosely() {
        List<DbQueryAssertion> queries = List.of(
                new DbQueryAssertion("count", "SELECT COUNT(*) FROM harness_session WHERE user_id = 3",
                        1, "scalar"),
                new DbQueryAssertion("rows", "SELECT id FROM harness_session", 2, "row_count"),
                new DbQueryAssertion("bool", "SELECT 1", true, "scalar"),
                new DbQueryAssertion("text", "SELECT 'ok'", "ok", "scalar"));
        OutcomeAssertions o = outcome(List.of(), List.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                queries);
        EvalCase c = caseWith(o);
        OutcomeEvidence evidence = new OutcomeEvidence(ws(), List.of(
                new OutcomeEvidence.DbCheckEvidence("count", queries.get(0).sql(), "scalar",
                        "1", "1", 1L, null),
                new OutcomeEvidence.DbCheckEvidence("rows", queries.get(1).sql(), "row_count",
                        "2", "10", 2L, null),
                new OutcomeEvidence.DbCheckEvidence("bool", "SELECT 1", "scalar", "true",
                        "1", 1L, null),
                new OutcomeEvidence.DbCheckEvidence("text", "SELECT 'ok'", "scalar", "ok",
                        "ok", 1L, null)));

        GraderResult r = grader.grade(c, evidenceWith(c, evidence));

        assertThat(r.verdict()).isEqualTo(GraderVerdict.PASS);
    }

    @Test
    void dbMismatchFailsWithActualVsExpected() {
        DbQueryAssertion q = new DbQueryAssertion("count",
                "SELECT COUNT(*) FROM harness_session", 1, "scalar");
        EvalCase c = caseWith(outcome(List.of(), List.of(), Map.of(), Map.of(), Map.of(),
                Map.of(), List.of(q)));
        OutcomeEvidence evidence = new OutcomeEvidence(ws(), List.of(
                new OutcomeEvidence.DbCheckEvidence("count", q.sql(), "scalar", "1",
                        "5", 5L, null)));

        GraderResult r = grader.grade(c, evidenceWith(c, evidence));
        assertThat(r.verdict()).isEqualTo(GraderVerdict.FAIL);
        assertThat(r.reason()).contains("expected 1 but got 5");
    }

    @Test
    void dbErrorEvidenceReturnsGraderError() {
        DbQueryAssertion q = new DbQueryAssertion("bad", "DELETE FROM harness_session", 0, "scalar");
        EvalCase c = caseWith(outcome(List.of(), List.of(), Map.of(), Map.of(), Map.of(),
                Map.of(), List.of(q)));
        OutcomeEvidence evidence = new OutcomeEvidence(ws(), List.of(
                new OutcomeEvidence.DbCheckEvidence("bad", q.sql(), "scalar", "0", null, null,
                        "invalid SQL: forbidden keyword 'DELETE'")));

        GraderResult r = grader.grade(c, evidenceWith(c, evidence));
        assertThat(r.verdict()).isEqualTo(GraderVerdict.ERROR);
        assertThat(r.reason()).contains("db query 'bad' failed")
                .contains("forbidden keyword 'DELETE'");
    }

    @Test
    void missingDbCheckEvidenceReturnsGraderError() {
        DbQueryAssertion q = new DbQueryAssertion("count", "SELECT 1", 1, "scalar");
        EvalCase c = caseWith(outcome(List.of(), List.of(), Map.of(), Map.of(), Map.of(),
                Map.of(), List.of(q)));
        OutcomeEvidence evidence = new OutcomeEvidence(ws(), List.of());
        GraderResult r = grader.grade(c, evidenceWith(c, evidence));
        assertThat(r.verdict()).isEqualTo(GraderVerdict.ERROR);
        assertThat(r.reason()).contains("db check evidence missing for 'count'");
    }

    @Test
    void looseComparisonRuleWorksForNumericBooleanAndString() {
        assertThat(OutcomeGrader.equalsLoose(1, "1")).isTrue();
        assertThat(OutcomeGrader.equalsLoose(1, "1.0")).isTrue();
        assertThat(OutcomeGrader.equalsLoose(1, "2")).isFalse();
        assertThat(OutcomeGrader.equalsLoose(true, "1")).isTrue();
        assertThat(OutcomeGrader.equalsLoose(false, "0")).isTrue();
        assertThat(OutcomeGrader.equalsLoose("ok", "ok")).isTrue();
        assertThat(OutcomeGrader.equalsLoose("ok", null)).isFalse();
    }

    @Test
    void legacyEvidenceJsonWithoutOutcomeOrFixtureDeserializesForRescore() throws Exception {
        EvalCase c = caseBuilder("c1").assertions(assertions().outputContains("OK").build()).build();
        com.fasterxml.jackson.databind.ObjectMapper mapper = uct8086.ai.eval.EvalTestSupport.mapper();
        java.util.Map<String, Object> legacy = new java.util.LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> legacyCase = new java.util.LinkedHashMap<>(
                mapper.convertValue(c, java.util.Map.class));
        legacyCase.remove("fixture");
        legacy.put("caseId", "c1");
        legacy.put("caseVersion", 1);
        legacy.put("epoch", 1);
        legacy.put("sessionId", "s");
        legacy.put("userId", 7);
        legacy.put("evalCase", legacyCase);
        legacy.put("turns", List.of());
        legacy.put("transcript", List.of());
        legacy.put("finalOutput", "OK");
        legacy.put("totalDurationMs", 1);
        legacy.put("inputTokens", 0);
        legacy.put("outputTokens", 0);
        legacy.put("totalTokens", 0);
        legacy.put("cost", 0.0);
        legacy.put("toolCalls", List.of());
        legacy.put("traceIds", List.of());
        legacy.put("outcome", null);
        String json = mapper.writeValueAsString(legacy);
        assertThat(json).doesNotContain("\"fixture\"");

        TrialEvidence deserialized = mapper.readValue(json, TrialEvidence.class);
        assertThat(deserialized.outcome()).isNull();
        assertThat(deserialized.fixture()).isNull();
        assertThat(grader.grade(c, deserialized).verdict()).isEqualTo(GraderVerdict.SKIP);

        EvalCase outcomeCase = caseWith(outcome(List.of("out/report.md"), List.of(), Map.of(),
                Map.of(), Map.of(), Map.of(), List.of()));
        assertThat(grader.grade(outcomeCase, deserialized).verdict())
                .isEqualTo(GraderVerdict.ERROR);
    }
}
