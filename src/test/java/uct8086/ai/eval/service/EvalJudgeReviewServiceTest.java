package uct8086.ai.eval.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uct8086.ai.eval.EvalTestSupport;
import uct8086.ai.eval.api.EvalJudgeReviewModels.CalibrationReport;
import uct8086.ai.eval.api.EvalJudgeReviewModels.JudgeReviewRequest;
import uct8086.ai.eval.api.EvalJudgeReviewModels.JudgeReviewView;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.GraderVerdict;
import uct8086.ai.eval.persistence.EvalJudgeReviewEntity;
import uct8086.ai.eval.persistence.EvalJudgeReviewMapper;
import uct8086.ai.eval.persistence.EvalRunEntity;
import uct8086.ai.eval.persistence.EvalTrialEntity;
import uct8086.ai.eval.stats.JudgeCalibrationCalculator;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/** Service-level tests for judge human review CRUD/calibration with in-memory store + mapper. */
class EvalJudgeReviewServiceTest {

    private InMemoryEvalStore store;
    private InMemoryJudgeReviewMapper reviewMapper;
    private EvalJudgeReviewService service;
    private final ObjectMapper objectMapper = EvalTestSupport.mapper();

    @BeforeEach
    void setUp() {
        store = new InMemoryEvalStore();
        reviewMapper = new InMemoryJudgeReviewMapper();
        service = new EvalJudgeReviewService(reviewMapper, store, objectMapper);
    }

    private void addRun(String runId, String suiteId) {
        EvalRunEntity run = new EvalRunEntity();
        run.setId(runId);
        run.setSuiteId(suiteId);
        run.setStatus("COMPLETED");
        run.setName(runId);
        run.setCreatedAt(LocalDateTime.now());
        store.insertRun(run);
    }

    private void addTrial(String id, String runId, String caseId, int epoch, String verdict,
                          String category, String risk, List<GraderResult> scores) throws Exception {
        EvalCase caseDef = EvalTestSupport.caseBuilder(caseId)
                .category(category)
                .risk(risk)
                .build();
        String evidenceJson = objectMapper.writeValueAsString(
                EvalTestSupport.evidence(caseDef, "output-" + caseId, List.of()));
        String scoresJson = objectMapper.writeValueAsString(scores == null ? List.of() : scores);
        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId(id);
        trial.setRunId(runId);
        trial.setCaseId(caseId);
        trial.setCaseVersion(1);
        trial.setEpoch(epoch);
        trial.setVerdict(verdict);
        trial.setEvidenceJson(evidenceJson);
        trial.setScoresJson(scoresJson);
        trial.setCreatedAt(LocalDateTime.now());
        store.insertTrial(trial);
    }

    private static GraderResult judgePass() {
        return GraderResult.pass("llm-judge", "judge-v1", true, 0.9, "ok", Map.of());
    }

    private static GraderResult judgeFail() {
        return GraderResult.fail("llm-judge", "judge-v1", true, 0.2, "bad", Map.of());
    }

    private static GraderResult outputPass() {
        return GraderResult.pass("output", "output-v1", true, 1.0, "ok", Map.of());
    }

    @Test
    void saveCreatesThenOverwritesSingleReviewPerTrial() throws Exception {
        addRun("run-1", "suite-1");
        addTrial("t1", "run-1", "case-a", 1, "SCORED_PASS", "math", "low",
                List.of(outputPass(), judgePass()));

        JudgeReviewView first = service.saveReview("t1",
                new JudgeReviewRequest(true, 0.85, "  good \r\n  note  "), 7L, "mofete");
        assertThat(first.id()).isNotBlank();
        assertThat(first.trialId()).isEqualTo("t1");
        assertThat(first.runId()).isEqualTo("run-1");
        assertThat(first.suiteId()).isEqualTo("suite-1");
        assertThat(first.caseId()).isEqualTo("case-a");
        assertThat(first.epoch()).isEqualTo(1);
        assertThat(first.reviewerUserId()).isEqualTo(7L);
        assertThat(first.reviewerUsername()).isEqualTo("mofete");
        assertThat(first.humanPass()).isTrue();
        assertThat(first.humanScore()).isEqualTo(0.85);
        assertThat(first.note()).isEqualTo("good \n  note");
        assertThat(first.judgeVerdict()).isEqualTo("PASS");
        assertThat(first.judgePass()).isTrue();
        assertThat(first.judgeSource()).isEqualTo(JudgeCalibrationCalculator.SOURCE_LLM_JUDGE);
        assertThat(first.agreesWithJudge()).isTrue();
        assertThat(first.createdAt()).isNotNull();
        assertThat(first.updatedAt()).isNotNull();
        assertThat(reviewMapper.rows()).hasSize(1);

        JudgeReviewView second = service.saveReview("t1",
                new JudgeReviewRequest(false, 0.25, "human disagrees"), 8L, "mofete2");
        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.reviewerUserId()).isEqualTo(8L);
        assertThat(second.reviewerUsername()).isEqualTo("mofete2");
        assertThat(second.humanPass()).isFalse();
        assertThat(second.humanScore()).isEqualTo(0.25);
        assertThat(second.note()).isEqualTo("human disagrees");
        assertThat(second.agreesWithJudge()).isFalse();
        assertThat(second.createdAt()).isEqualTo(first.createdAt());
        assertThat(reviewMapper.rows()).hasSize(1);

        JudgeReviewView fetched = service.getReview("t1");
        assertThat(fetched.reviewerUsername()).isEqualTo("mofete2");
        assertThat(fetched.humanPass()).isFalse();

        assertThat(service.deleteReview("t1", 8L, "mofete2").deleted()).isTrue();
        assertThat(reviewMapper.rows()).isEmpty();
        assertThatThrownBy(() -> service.getReview("t1"))
                .isInstanceOf(EvalError.NotFound.class);
        assertThatThrownBy(() -> service.deleteReview("t1", 8L, "mofete2"))
                .isInstanceOf(EvalError.NotFound.class);
    }

    @Test
    void saveSnapshotUsesFallbackAndNonScoredJudgeLabels() throws Exception {
        addRun("run-1", "suite-1");
        addTrial("t-fallback", "run-1", "case-b", 1, "SCORED_FAIL", "chat", "high",
                List.of(outputPass()));
        addTrial("t-limit", "run-1", "case-c", 1, "LIMIT", "chat", "medium",
                List.of(judgePass()));

        JudgeReviewView fallback = service.saveReview("t-fallback",
                new JudgeReviewRequest(false, null, null), 7L, "mofete");
        assertThat(fallback.judgePass()).isFalse();
        assertThat(fallback.judgeVerdict()).isEqualTo("SCORED_FAIL");
        assertThat(fallback.judgeSource())
                .isEqualTo(JudgeCalibrationCalculator.SOURCE_TRIAL_VERDICT_FALLBACK);
        assertThat(fallback.agreesWithJudge()).isTrue();
        assertThat(fallback.note()).isNull();
        assertThat(fallback.humanScore()).isNull();

        JudgeReviewView limit = service.saveReview("t-limit",
                new JudgeReviewRequest(true, null, "timed out but judge saw enough"),
                7L, "mofete");
        assertThat(limit.judgeVerdict()).isEqualTo("PASS");
        assertThat(limit.judgePass()).isNull();
        assertThat(limit.agreesWithJudge()).isNull();
    }

    @Test
    void saveValidationRejectsMissingFieldsBadScoreLongNoteAndUnknownTrial() throws Exception {
        addRun("run-1", "suite-1");
        addTrial("t1", "run-1", "case-a", 1, "SCORED_PASS", "math", "low", List.of(judgePass()));
        addTrial("orphan", "missing-run", "case-a", 1, "SCORED_PASS", "math", "low",
                List.of(judgePass()));

        assertThatThrownBy(() -> service.saveReview(" ", new JudgeReviewRequest(true, null, null),
                7L, "mofete")).isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.saveReview("t1", null, 7L, "mofete"))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.saveReview("t1", new JudgeReviewRequest(null, null, null),
                7L, "mofete")).isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.saveReview("t1", new JudgeReviewRequest(true, -0.1, null),
                7L, "mofete")).isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.saveReview("t1", new JudgeReviewRequest(true, 1.1, null),
                7L, "mofete")).isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.saveReview("t1",
                new JudgeReviewRequest(true, Double.NaN, null), 7L, "mofete"))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.saveReview("t1",
                new JudgeReviewRequest(true, null, "x".repeat(1001)), 7L, "mofete"))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.saveReview("t1",
                new JudgeReviewRequest(true, null, null), null, "mofete"))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.saveReview("missing",
                new JudgeReviewRequest(true, null, null), 7L, "mofete"))
                .isInstanceOf(EvalError.NotFound.class);
        assertThatThrownBy(() -> service.saveReview("orphan",
                new JudgeReviewRequest(true, null, null), 7L, "mofete"))
                .isInstanceOf(EvalError.NotFound.class);

        // Score is rounded to 4 decimals (DECIMAL(5,4)) and whitespace/control note becomes null.
        JudgeReviewView rounded = service.saveReview("t1",
                new JudgeReviewRequest(true, 0.123456, " \n \t "), 7L, "mofete");
        assertThat(rounded.humanScore()).isEqualTo(0.1235);
        assertThat(rounded.note()).isNull();
    }

    @Test
    void calibrationValidatesFiltersAndAggregatesRunOrSuite() throws Exception {
        addRun("run-1", "suite-1");
        addRun("run-2", "suite-1");
        addRun("run-3", "suite-2");
        addTrial("t1", "run-1", "a", 1, "SCORED_PASS", "math", "low", List.of(judgePass()));
        addTrial("t2", "run-1", "b", 1, "SCORED_FAIL", "math", "high", List.of(judgeFail()));
        addTrial("t3", "run-2", "c", 1, "SCORED_PASS", "chat", "low", List.of(judgePass()));
        addTrial("t4", "run-3", "d", 1, "SCORED_FAIL", "other", "low", List.of(judgeFail()));
        service.saveReview("t1", new JudgeReviewRequest(true, null, null), 7L, "mofete");
        service.saveReview("t2", new JudgeReviewRequest(true, null, null), 7L, "mofete");
        service.saveReview("t3", new JudgeReviewRequest(false, null, null), 7L, "mofete");
        service.saveReview("t4", new JudgeReviewRequest(false, null, null), 7L, "mofete");

        assertThatThrownBy(() -> service.calibration(null, null))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.calibration(" ", " "))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.calibration("suite-1", "run-3"))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.calibration(null, "missing"))
                .isInstanceOf(EvalError.NotFound.class);

        CalibrationReport runReport = service.calibration(null, "run-1");
        assertThat(runReport.suiteId()).isEqualTo("suite-1");
        assertThat(runReport.runId()).isEqualTo("run-1");
        assertThat(runReport.totalTrials()).isEqualTo(2);
        assertThat(runReport.reviewedCount()).isEqualTo(2);
        assertThat(runReport.decisiveReviewedCount()).isEqualTo(2);
        // t1 TP, t2 FN (human pass, judge fail)
        assertThat(runReport.confusionMatrix().truePositive()).isEqualTo(1);
        assertThat(runReport.confusionMatrix().falseNegative()).isEqualTo(1);
        assertThat(runReport.agreementRate()).isCloseTo(0.5, within(1e-9));
        assertThat(runReport.cohenKappa()).isNotNull();

        CalibrationReport suiteReport = service.calibration("suite-1", null);
        assertThat(suiteReport.suiteId()).isEqualTo("suite-1");
        assertThat(suiteReport.runId()).isNull();
        assertThat(suiteReport.totalTrials()).isEqualTo(3);
        assertThat(suiteReport.reviewedCount()).isEqualTo(3);
        // t1 TP, t2 FN, t3 FP (human fail, judge pass)
        assertThat(suiteReport.confusionMatrix().truePositive()).isEqualTo(1);
        assertThat(suiteReport.confusionMatrix().falseNegative()).isEqualTo(1);
        assertThat(suiteReport.confusionMatrix().falsePositive()).isEqualTo(1);
        assertThat(suiteReport.confusionMatrix().trueNegative()).isZero();
        assertThat(suiteReport.coverage()).isCloseTo(1.0, within(1e-9));
        assertThat(suiteReport.byCategory()).extracting(c -> c.value())
                .containsExactly("chat", "math");

        CalibrationReport empty = service.calibration("no-such-suite", null);
        assertThat(empty.totalTrials()).isZero();
        assertThat(empty.coverage()).isNull();
        assertThat(empty.agreementRate()).isNull();
    }

    /** Minimal in-memory {@link EvalJudgeReviewMapper} mirroring the SQL table semantics. */
    private static final class InMemoryJudgeReviewMapper implements EvalJudgeReviewMapper {
        private final Map<String, EvalJudgeReviewEntity> byTrial = new LinkedHashMap<>();

        List<EvalJudgeReviewEntity> rows() {
            return new ArrayList<>(byTrial.values());
        }

        @Override
        public EvalJudgeReviewEntity findByTrialId(String trialId) {
            EvalJudgeReviewEntity row = byTrial.get(trialId);
            return row == null ? null : copy(row);
        }

        @Override
        public List<EvalJudgeReviewEntity> findByRunId(String runId) {
            return byTrial.values().stream()
                    .filter(r -> runId != null && runId.equals(r.getRunId()))
                    .map(InMemoryJudgeReviewMapper::copy).toList();
        }

        @Override
        public List<EvalJudgeReviewEntity> findBySuiteId(String suiteId) {
            return byTrial.values().stream()
                    .filter(r -> suiteId != null && suiteId.equals(r.getSuiteId()))
                    .map(InMemoryJudgeReviewMapper::copy).toList();
        }

        @Override
        public int insertRow(EvalJudgeReviewEntity entity) {
            if (byTrial.containsKey(entity.getTrialId())) {
                throw new IllegalStateException("duplicate trial_id " + entity.getTrialId());
            }
            byTrial.put(entity.getTrialId(), copy(entity));
            return 1;
        }

        @Override
        public int updateRow(EvalJudgeReviewEntity entity) {
            if (!byTrial.containsKey(entity.getTrialId())) {
                return 0;
            }
            byTrial.put(entity.getTrialId(), copy(entity));
            return 1;
        }

        @Override
        public int deleteByTrialId(String trialId) {
            return byTrial.remove(trialId) == null ? 0 : 1;
        }

        private static EvalJudgeReviewEntity copy(EvalJudgeReviewEntity e) {
            EvalJudgeReviewEntity c = new EvalJudgeReviewEntity();
            c.setId(e.getId());
            c.setTrialId(e.getTrialId());
            c.setRunId(e.getRunId());
            c.setSuiteId(e.getSuiteId());
            c.setCaseId(e.getCaseId());
            c.setEpoch(e.getEpoch());
            c.setReviewerUserId(e.getReviewerUserId());
            c.setReviewerUsername(e.getReviewerUsername());
            c.setHumanPass(e.getHumanPass());
            c.setHumanScore(e.getHumanScore());
            c.setNote(e.getNote());
            c.setJudgeVerdict(e.getJudgeVerdict());
            c.setJudgePass(e.getJudgePass());
            c.setJudgeSource(e.getJudgeSource());
            c.setCreatedAt(e.getCreatedAt());
            c.setUpdatedAt(e.getUpdatedAt());
            return c;
        }
    }
}
