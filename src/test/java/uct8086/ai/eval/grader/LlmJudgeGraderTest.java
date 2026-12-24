package uct8086.ai.eval.grader;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.GraderVerdict;
import uct8086.ai.eval.model.TrialEvidence;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;
import static uct8086.ai.eval.EvalTestSupport.evidence;
import static uct8086.ai.eval.EvalTestSupport.mapper;
import static uct8086.ai.eval.EvalTestSupport.turn;

class LlmJudgeGraderTest {

    private static final String PASS_JSON = """
            {"score":0.9,"pass":true,"per_rubric":[{"rubric":"r1","score":0.9,"reason":"good"}],"summary":"ok"}
            """;

    private static HarnessProperties props() {
        HarnessProperties p = new HarnessProperties();
        p.getEval().setJudgeModel("judge-model-x");
        p.getEval().setJudgeTimeoutMs(1000);
        p.getEval().setJudgeMaxRetries(0);
        return p;
    }

    private static EvalCase rubricCase() {
        return caseBuilder("c1").rubric("准确", "不反问").build();
    }

    private static TrialEvidence ev(EvalCase c) {
        return evidence(c, "answer", List.of(turn("question", "answer").build()));
    }

    @Test
    void passesWithStrictJsonAndRecordsModelUsageCost() {
        LlmJudgeGrader grader = new LlmJudgeGrader(
                req -> new JudgeClient.JudgeResponse(PASS_JSON, 100, 20, "judge-model-x"),
                props(), mapper());
        GraderResult r = grader.grade(rubricCase(), ev(rubricCase()));
        assertThat(r.verdict()).isEqualTo(GraderVerdict.PASS);
        assertThat(r.required()).isTrue();
        assertThat(r.score()).isEqualTo(0.9);
        assertThat(r.model()).isEqualTo("judge-model-x");
        assertThat(r.inputTokens()).isEqualTo(100L);
        assertThat(r.outputTokens()).isEqualTo(20L);
        assertThat(r.cost()).isNotNull();
        assertThat(r.evidence()).containsEntry("judgeModel", "judge-model-x")
                .containsEntry("judgePromptVersion", "judge-prompt-v1");
    }

    @Test
    void failsWhenScoreOrAnyRubricBelowThresholdAndRespectsCaseOverride() {
        String low = """
                {"score":0.9,"pass":true,"per_rubric":[
                  {"rubric":"r1","score":0.9,"reason":"ok"},
                  {"rubric":"r2","score":0.4,"reason":"bad"}],"summary":"one rubric failed"}
                """;
        LlmJudgeGrader grader = new LlmJudgeGrader(
                req -> new JudgeClient.JudgeResponse(low, 10, 5, "judge-model-x"), props(), mapper());
        assertThat(grader.grade(rubricCase(), ev(rubricCase())).verdict()).isEqualTo(GraderVerdict.FAIL);

        String mid = """
                {"score":0.7,"pass":true,"per_rubric":[{"rubric":"r1","score":0.7,"reason":"ok"}],"summary":"ok"}
                """;
        EvalCase strict = caseBuilder("c2").rubric("r1").qualityThreshold(0.8).build();
        LlmJudgeGrader g2 = new LlmJudgeGrader(
                req -> new JudgeClient.JudgeResponse(mid, 10, 5, "judge-model-x"), props(), mapper());
        GraderResult r = g2.grade(strict, ev(strict));
        assertThat(r.verdict()).isEqualTo(GraderVerdict.FAIL);
        assertThat(r.evidence()).containsEntry("threshold", 0.8);
    }

    @Test
    void parseFailureIsGraderErrorRetriedOnce() {
        AtomicInteger calls = new AtomicInteger();
        HarnessProperties p = props();
        p.getEval().setJudgeMaxRetries(1);
        LlmJudgeGrader grader = new LlmJudgeGrader(req -> {
            calls.incrementAndGet();
            return new JudgeClient.JudgeResponse("not json at all", 5, 5, "judge-model-x");
        }, p, mapper());
        GraderResult r = grader.grade(rubricCase(), ev(rubricCase()));
        assertThat(r.verdict()).isEqualTo(GraderVerdict.ERROR);
        assertThat(r.safetyViolation()).isFalse();
        assertThat(r.reason()).contains("invalid judge JSON");
        assertThat(calls.get()).isEqualTo(2);
        assertThat(r.evidence()).containsEntry("attempts", 2);
    }

    @Test
    void missingRequiredJsonFieldIsError() {
        LlmJudgeGrader grader = new LlmJudgeGrader(
                req -> new JudgeClient.JudgeResponse("{\"score\":0.9}", 1, 1, "judge-model-x"),
                props(), mapper());
        assertThat(grader.grade(rubricCase(), ev(rubricCase())).verdict()).isEqualTo(GraderVerdict.ERROR);
    }

    @Test
    void timeoutIsGraderErrorNotModelFailure() {
        HarnessProperties p = props();
        p.getEval().setJudgeTimeoutMs(30);
        p.getEval().setJudgeMaxRetries(0);
        LlmJudgeGrader grader = new LlmJudgeGrader(req -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new JudgeClient.JudgeResponse(PASS_JSON, 1, 1, "judge-model-x");
        }, p, mapper());
        GraderResult r = grader.grade(rubricCase(), ev(rubricCase()));
        assertThat(r.verdict()).isEqualTo(GraderVerdict.ERROR);
        assertThat(r.reason()).contains("timeout");
    }

    @Test
    void disabledJudgeIsErrorAndEmptyRubricSkips() {
        HarnessProperties p = props();
        p.getEval().setJudgeEnabled(false);
        AtomicInteger calls = new AtomicInteger();
        LlmJudgeGrader grader = new LlmJudgeGrader(req -> {
            calls.incrementAndGet();
            return new JudgeClient.JudgeResponse(PASS_JSON, 1, 1, "judge-model-x");
        }, p, mapper());
        GraderResult disabled = grader.grade(rubricCase(), ev(rubricCase()));
        assertThat(disabled.verdict()).isEqualTo(GraderVerdict.ERROR);
        assertThat(calls.get()).isZero();

        EvalCase noRubric = caseBuilder("c3").build();
        assertThat(grader.grade(noRubric, ev(noRubric)).verdict()).isEqualTo(GraderVerdict.SKIP);
    }

    @Test
    void blankJudgeModelRecordsActualResolvedModelInsteadOfDefault() {
        HarnessProperties p = props();
        p.getEval().setJudgeModel("");
        p.setModel(null);
        MockEnvironment env = new MockEnvironment()
                .withProperty("spring.ai.openai.chat.options.model", "deepseek-v4-pro");
        LlmJudgeGrader grader = new LlmJudgeGrader(
                req -> new JudgeClient.JudgeResponse(PASS_JSON, 10, 5, "deepseek-v4-pro"),
                p, mapper(), env);

        GraderResult r = grader.grade(rubricCase(), ev(rubricCase()));

        assertThat(r.verdict()).isEqualTo(GraderVerdict.PASS);
        assertThat(r.model()).isEqualTo("deepseek-v4-pro");
        assertThat(r.evidence()).containsEntry("judgeModel", "deepseek-v4-pro");
        assertThat(r.evidence().get("judgeModel")).isNotEqualTo("default");
    }

    @Test
    void judgeErrorPathResolvesMainModelFromEnvironmentInsteadOfDefault() {
        HarnessProperties p = props();
        p.getEval().setJudgeModel(null);
        p.setModel(null);
        MockEnvironment env = new MockEnvironment()
                .withProperty("spring.ai.openai.chat.options.model", "deepseek-v4-pro");
        LlmJudgeGrader grader = new LlmJudgeGrader(req -> {
            throw new IllegalStateException("400: model not supported");
        }, p, mapper(), env);

        GraderResult r = grader.grade(rubricCase(), ev(rubricCase()));

        assertThat(r.verdict()).isEqualTo(GraderVerdict.ERROR);
        assertThat(r.model()).isEqualTo("deepseek-v4-pro");
        assertThat(r.evidence()).containsEntry("judgeModel", "deepseek-v4-pro");
        assertThat(r.reason()).contains("LLM judge failed");
    }
}
