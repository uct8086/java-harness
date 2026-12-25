package uct8086.ai.eval.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import uct8086.ai.eval.api.EvalJudgeReviewModels.CalibrationReport;
import uct8086.ai.eval.api.EvalJudgeReviewModels.DeleteJudgeReviewResponse;
import uct8086.ai.eval.api.EvalJudgeReviewModels.JudgeReviewRequest;
import uct8086.ai.eval.api.EvalJudgeReviewModels.JudgeReviewView;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.TrialEvidence;
import uct8086.ai.eval.persistence.EvalJudgeReviewEntity;
import uct8086.ai.eval.persistence.EvalJudgeReviewMapper;
import uct8086.ai.eval.persistence.EvalRunEntity;
import uct8086.ai.eval.persistence.EvalTrialEntity;
import uct8086.ai.eval.stats.JudgeCalibrationCalculator;
import uct8086.ai.eval.stats.JudgeCalibrationCalculator.JudgeLabel;
import uct8086.ai.eval.stats.JudgeCalibrationCalculator.TrialFact;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * LLM Judge human review + calibration statistics (P2 phase B).
 *
 * <p>Single-reviewer design: one review row per trial; any allow-listed eval user may
 * overwrite/delete it (the latest reviewer is recorded and overwrites reviewer info).
 * Calibration always extracts the judge label from the trial's current scores/verdict
 * (not from the review snapshot), so offline rescore is reflected immediately.
 */
@Service
public class EvalJudgeReviewService {

    private static final Logger log = LoggerFactory.getLogger(EvalJudgeReviewService.class);
    private static final TypeReference<List<GraderResult>> SCORES_TYPE = new TypeReference<>() {};
    private static final int MAX_NOTE_CHARS = 1000;

    private final EvalJudgeReviewMapper reviewMapper;
    private final EvalStore store;
    private final ObjectMapper objectMapper;

    @Autowired
    public EvalJudgeReviewService(EvalJudgeReviewMapper reviewMapper,
                                  EvalStore store,
                                  ObjectMapper objectMapper) {
        this.reviewMapper = reviewMapper;
        this.store = store;
        this.objectMapper = objectMapper;
    }

    // ========== Review CRUD ==========

    public JudgeReviewView saveReview(String trialId, JudgeReviewRequest request,
                                      Long reviewerUserId, String reviewerUsername) {
        if (trialId == null || trialId.isBlank()) {
            throw new EvalError.Validation("trialId is required");
        }
        if (request == null) {
            throw new EvalError.Validation("请求体不能为空");
        }
        if (request.humanPass() == null) {
            throw new EvalError.Validation("humanPass is required (true/false)");
        }
        if (reviewerUserId == null) {
            throw new EvalError.Validation("reviewer user is required");
        }
        Double humanScore = normalizeScore(request.humanScore());
        String note = normalizeNote(request.note());

        EvalTrialEntity trial = requireTrial(trialId);
        EvalRunEntity run = store.findRun(trial.getRunId())
                .orElseThrow(() -> new EvalError.NotFound("run not found: " + trial.getRunId()));
        JudgeLabel label = JudgeCalibrationCalculator.extractJudgeLabel(
                trial.getVerdict(), parseScores(trial.getScoresJson()));

        LocalDateTime now = LocalDateTime.now();
        EvalJudgeReviewEntity existing = reviewMapper.findByTrialId(trial.getId());
        EvalJudgeReviewEntity entity = existing != null ? existing : new EvalJudgeReviewEntity();
        if (existing == null) {
            entity.setId(UUID.randomUUID().toString());
            entity.setCreatedAt(now);
        }
        entity.setTrialId(trial.getId());
        entity.setRunId(trial.getRunId());
        entity.setSuiteId(run.getSuiteId());
        entity.setCaseId(trial.getCaseId());
        entity.setEpoch(trial.getEpoch() == null ? 1 : trial.getEpoch());
        entity.setReviewerUserId(reviewerUserId);
        entity.setReviewerUsername(normalizeUsername(reviewerUsername));
        entity.setHumanPass(request.humanPass());
        entity.setHumanScore(humanScore);
        entity.setNote(note);
        entity.setJudgeVerdict(label.judgeVerdict());
        entity.setJudgePass(label.judgePass());
        entity.setJudgeSource(label.source());
        entity.setUpdatedAt(now);
        if (existing == null) {
            reviewMapper.insertRow(entity);
        } else {
            reviewMapper.updateRow(entity);
        }
        log.info("[EVAL-JUDGE-REVIEW] saved trialId={} runId={} suite={} reviewer={} humanPass={} "
                        + "humanScore={} judgeVerdict={} judgePass={} judgeSource={} overwritten={}",
                trial.getId(), trial.getRunId(), run.getSuiteId(), entity.getReviewerUsername(),
                entity.getHumanPass(), entity.getHumanScore(), entity.getJudgeVerdict(),
                entity.getJudgePass(), entity.getJudgeSource(), existing != null);
        return toView(entity);
    }

    public JudgeReviewView getReview(String trialId) {
        if (trialId == null || trialId.isBlank()) {
            throw new EvalError.Validation("trialId is required");
        }
        EvalTrialEntity trial = requireTrial(trialId);
        EvalJudgeReviewEntity entity = reviewMapper.findByTrialId(trial.getId());
        if (entity == null) {
            throw new EvalError.NotFound("trial judge review not found: " + trialId);
        }
        return toView(entity);
    }

    public DeleteJudgeReviewResponse deleteReview(String trialId, Long actorUserId, String actorUsername) {
        if (trialId == null || trialId.isBlank()) {
            throw new EvalError.Validation("trialId is required");
        }
        EvalTrialEntity trial = requireTrial(trialId);
        EvalJudgeReviewEntity existing = reviewMapper.findByTrialId(trial.getId());
        if (existing == null) {
            throw new EvalError.NotFound("trial judge review not found: " + trialId);
        }
        int deleted = reviewMapper.deleteByTrialId(trial.getId());
        if (deleted <= 0) {
            throw new EvalError.NotFound("trial judge review not found: " + trialId);
        }
        log.info("[EVAL-JUDGE-REVIEW] deleted trialId={} runId={} previousReviewer={} actorUserId={} actor={}",
                trial.getId(), trial.getRunId(), existing.getReviewerUsername(),
                actorUserId, normalizeUsername(actorUsername));
        return new DeleteJudgeReviewResponse(true);
    }

    // ========== Calibration ==========

    public CalibrationReport calibration(String suiteId, String runId) {
        String effectiveSuiteId = normalizeFilter(suiteId);
        String effectiveRunId = normalizeFilter(runId);
        if (effectiveSuiteId == null && effectiveRunId == null) {
            throw new EvalError.Validation("suiteId 或 runId 必填（至少提供一个筛选条件）");
        }
        List<EvalTrialEntity> trialEntities;
        List<EvalJudgeReviewEntity> reviewRows;
        if (effectiveRunId != null) {
            EvalRunEntity run = store.findRun(effectiveRunId)
                    .orElseThrow(() -> new EvalError.NotFound("run not found: " + effectiveRunId));
            if (effectiveSuiteId != null && !effectiveSuiteId.equals(run.getSuiteId())) {
                throw new EvalError.Validation("runId " + effectiveRunId
                        + " belongs to suite '" + run.getSuiteId() + "', not '" + effectiveSuiteId + "'");
            }
            effectiveSuiteId = run.getSuiteId();
            trialEntities = store.listTrials(effectiveRunId);
            reviewRows = reviewMapper.findByRunId(effectiveRunId);
        } else {
            trialEntities = store.listTrialsBySuiteId(effectiveSuiteId);
            reviewRows = reviewMapper.findBySuiteId(effectiveSuiteId);
        }

        List<TrialFact> facts = new ArrayList<>();
        if (trialEntities != null) {
            for (EvalTrialEntity trial : trialEntities) {
                if (trial == null || trial.getId() == null) {
                    continue;
                }
                TrialEvidence evidence = parseEvidence(trial.getEvidenceJson());
                String category = evidence == null || evidence.evalCase() == null
                        ? "uncategorized" : evidence.evalCase().categoryOrUnknown();
                String risk = evidence == null || evidence.evalCase() == null
                        ? "unspecified" : evidence.evalCase().riskOrUnknown();
                facts.add(new TrialFact(
                        trial.getId(),
                        trial.getRunId(),
                        trial.getCaseId(),
                        trial.getEpoch() == null ? 1 : trial.getEpoch(),
                        trial.getVerdict(),
                        category,
                        risk,
                        parseScores(trial.getScoresJson())));
            }
        }
        Map<String, Boolean> humanByTrial = new LinkedHashMap<>();
        if (reviewRows != null) {
            for (EvalJudgeReviewEntity row : reviewRows) {
                if (row != null && row.getTrialId() != null && row.getHumanPass() != null) {
                    humanByTrial.put(row.getTrialId(), row.getHumanPass());
                }
            }
        }
        return JudgeCalibrationCalculator.compute(effectiveSuiteId, effectiveRunId,
                facts, humanByTrial);
    }

    // ========== Validation / mapping helpers ==========

    private EvalTrialEntity requireTrial(String trialId) {
        return store.findTrial(trialId)
                .orElseThrow(() -> new EvalError.NotFound("trial not found: " + trialId));
    }

    private static Double normalizeScore(Double value) {
        if (value == null) {
            return null;
        }
        if (value.isNaN() || value.isInfinite() || value < 0.0 || value > 1.0) {
            throw new EvalError.Validation("humanScore must be between 0 and 1");
        }
        return BigDecimal.valueOf(value).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }

    private static String normalizeNote(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder sb = new StringBuilder(normalized.length());
        for (int i = 0; i < normalized.length(); i++) {
            char ch = normalized.charAt(i);
            if (ch == '\n' || ch == '\t') {
                sb.append(ch);
            } else if (ch < 0x20 || (ch >= 0x7f && ch <= 0x9f)) {
                // drop C0/C1 control characters and DEL
            } else {
                sb.append(ch);
            }
        }
        String cleaned = sb.toString().trim();
        if (cleaned.isEmpty()) {
            return null;
        }
        if (cleaned.length() > MAX_NOTE_CHARS) {
            throw new EvalError.Validation("note must be at most " + MAX_NOTE_CHARS + " characters");
        }
        return cleaned;
    }

    private static String normalizeUsername(String username) {
        if (username == null || username.isBlank()) {
            return null;
        }
        String trimmed = username.trim();
        return trimmed.length() > 128 ? trimmed.substring(0, 128) : trimmed;
    }

    private static String normalizeFilter(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private JudgeReviewView toView(EvalJudgeReviewEntity entity) {
        Boolean judgePass = entity.getJudgePass();
        boolean humanPass = Boolean.TRUE.equals(entity.getHumanPass());
        Boolean agrees = judgePass == null ? null : (humanPass == judgePass);
        return new JudgeReviewView(
                entity.getId(),
                entity.getTrialId(),
                entity.getRunId(),
                entity.getSuiteId(),
                entity.getCaseId(),
                entity.getEpoch() == null ? 1 : entity.getEpoch(),
                entity.getReviewerUserId(),
                entity.getReviewerUsername(),
                humanPass,
                entity.getHumanScore(),
                entity.getNote(),
                entity.getJudgeVerdict(),
                judgePass,
                entity.getJudgeSource(),
                agrees,
                toInstant(entity.getCreatedAt()),
                toInstant(entity.getUpdatedAt()));
    }

    private List<GraderResult> parseScores(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<GraderResult> parsed = objectMapper.readValue(json, SCORES_TYPE);
            return parsed == null ? List.of() : parsed;
        } catch (Exception e) {
            log.warn("[EVAL-JUDGE-REVIEW] failed to parse trial scores: {}", e.getMessage());
            return List.of();
        }
    }

    private TrialEvidence parseEvidence(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, TrialEvidence.class);
        } catch (Exception e) {
            log.warn("[EVAL-JUDGE-REVIEW] failed to parse trial evidence: {}", e.getMessage());
            return null;
        }
    }

    private static Instant toInstant(LocalDateTime ldt) {
        return ldt == null ? null : ldt.atZone(ZoneId.systemDefault()).toInstant();
    }
}
