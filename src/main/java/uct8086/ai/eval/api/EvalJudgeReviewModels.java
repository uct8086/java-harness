package uct8086.ai.eval.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stable REST DTO contract for LLM Judge human review and calibration statistics
 * (P2 phase B). Definitions/limits are documented in docs/evaluation.md §18.
 */
public final class EvalJudgeReviewModels {

    private EvalJudgeReviewModels() {
    }

    /** POST /api/eval/trials/{trialId}/judge-review request body. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record JudgeReviewRequest(
            Boolean humanPass,
            Double humanScore,
            String note
    ) {
    }

    /** One persisted human review (single review per trial; later write overwrites). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record JudgeReviewView(
            String id,
            String trialId,
            String runId,
            String suiteId,
            String caseId,
            int epoch,
            Long reviewerUserId,
            String reviewerUsername,
            boolean humanPass,
            Double humanScore,
            String note,
            String judgeVerdict,
            Boolean judgePass,
            String judgeSource,
            Boolean agreesWithJudge,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DeleteJudgeReviewResponse(boolean deleted) {
    }

    /**
     * Confusion matrix for human vs judge PASS/FAIL decisions. Positive class = PASS,
     * actual = humanPass, predicted = judgePass; explicit named counts are provided so
     * callers never have to guess the convention.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ConfusionMatrix(
            int truePositive,
            int trueNegative,
            int falsePositive,
            int falseNegative,
            int humanPassJudgePass,
            int humanFailJudgeFail,
            int humanFailJudgePass,
            int humanPassJudgeFail,
            int total
    ) {
    }

    /** One calibration slice (category / risk) with the same core metrics as the report. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CalibrationSlice(
            String dimension,
            String value,
            int totalTrials,
            int totalScoredTrials,
            int nonDecisiveTrials,
            int reviewedCount,
            int reviewedScoredCount,
            int unreviewedCount,
            int unreviewedScoredCount,
            Double coverage,
            Double totalCoverage,
            int decisiveReviewedCount,
            int excludedFromAgreementCount,
            ConfusionMatrix confusionMatrix,
            Double agreementRate,
            Double cohenKappa,
            Double humanPassRate,
            Double judgePassRate,
            Map<String, Integer> judgeSourceCounts
    ) {
        public CalibrationSlice {
            judgeSourceCounts = judgeSourceCounts == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(judgeSourceCounts));
        }
    }

    /** GET /api/eval/calibration response. Nullable rates mean "no eligible denominator". */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CalibrationReport(
            String suiteId,
            String runId,
            int totalTrials,
            int totalScoredTrials,
            int nonDecisiveTrials,
            int reviewedCount,
            int reviewedScoredCount,
            int unreviewedCount,
            int unreviewedScoredCount,
            Double coverage,
            Double totalCoverage,
            int decisiveReviewedCount,
            int excludedFromAgreementCount,
            int reviewedWithoutDecisiveJudgeCount,
            ConfusionMatrix confusionMatrix,
            Double agreementRate,
            Double cohenKappa,
            Double humanPassRate,
            Double judgePassRate,
            Map<String, Integer> judgeSourceCounts,
            List<CalibrationSlice> byCategory,
            List<CalibrationSlice> byRisk,
            Instant generatedAt
    ) {
        public CalibrationReport {
            judgeSourceCounts = judgeSourceCounts == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(judgeSourceCounts));
            byCategory = byCategory == null ? List.of() : List.copyOf(byCategory);
            byRisk = byRisk == null ? List.of() : List.copyOf(byRisk);
        }
    }
}
