package uct8086.ai.eval.stats;

import org.junit.jupiter.api.Test;
import uct8086.ai.eval.api.EvalJudgeReviewModels.CalibrationReport;
import uct8086.ai.eval.api.EvalJudgeReviewModels.CalibrationSlice;
import uct8086.ai.eval.api.EvalJudgeReviewModels.ConfusionMatrix;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.stats.JudgeCalibrationCalculator.JudgeLabel;
import uct8086.ai.eval.stats.JudgeCalibrationCalculator.TrialFact;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static uct8086.ai.eval.stats.JudgeCalibrationCalculator.SOURCE_LLM_JUDGE;
import static uct8086.ai.eval.stats.JudgeCalibrationCalculator.SOURCE_LLM_JUDGE_AGGREGATE;
import static uct8086.ai.eval.stats.JudgeCalibrationCalculator.SOURCE_NONE;
import static uct8086.ai.eval.stats.JudgeCalibrationCalculator.SOURCE_TRIAL_VERDICT_FALLBACK;
import static uct8086.ai.eval.stats.JudgeCalibrationCalculator.SOURCE_TRIAL_VERDICT_MULTI_JUDGE;

class JudgeCalibrationCalculatorTest {

    private static GraderResult judge(String verdict) {
        return switch (verdict) {
            case "PASS" -> GraderResult.pass("llm-judge", "judge-v1", true, 0.9, "ok", Map.of());
            case "FAIL" -> GraderResult.fail("llm-judge", "judge-v1", true, 0.2, "bad", Map.of());
            case "ERROR" -> GraderResult.error("llm-judge", "judge-v1", true, "boom", Map.of());
            default -> GraderResult.skip("llm-judge", "judge-v1", "no rubric");
        };
    }

    private static GraderResult outputPass() {
        return GraderResult.pass("output", "output-v1", true, 1.0, "ok", Map.of());
    }

    private static TrialFact fact(String id, String verdict, String category, String risk,
                                  GraderResult... scores) {
        return new TrialFact(id, "run-1", "case-" + id, 1, verdict, category, risk, List.of(scores));
    }

    @Test
    void cohenKappaMatchesStandardExamplesAndHandlesDegenerateDenominators() {
        // Standard 2x2 example: TP=20, TN=15, FP=5, FN=10 -> po=0.7, pe=0.5 -> kappa=0.4.
        assertThat(JudgeCalibrationCalculator.cohenKappa(20, 15, 5, 10))
                .isCloseTo(0.4, within(1e-9));
        // Balanced chance-level agreement -> kappa=0.
        assertThat(JudgeCalibrationCalculator.cohenKappa(10, 10, 10, 10))
                .isCloseTo(0.0, within(1e-9));
        // Perfect balanced agreement -> kappa=1.
        assertThat(JudgeCalibrationCalculator.cohenKappa(10, 10, 0, 0))
                .isCloseTo(1.0, within(1e-9));
        // No samples -> null.
        assertThat(JudgeCalibrationCalculator.cohenKappa(0, 0, 0, 0)).isNull();
        // Single-class degenerate distributions (pe == 1, denominator 0) -> null.
        assertThat(JudgeCalibrationCalculator.cohenKappa(5, 0, 0, 0)).isNull();
        assertThat(JudgeCalibrationCalculator.cohenKappa(0, 5, 0, 0)).isNull();
        // One rater constant + other mixed: chance agreement only -> kappa 0 (not degenerate).
        assertThat(JudgeCalibrationCalculator.cohenKappa(3, 0, 0, 2))
                .isCloseTo(0.0, within(1e-9));
    }

    @Test
    void extractJudgeLabelPrefersSingleJudgeThenFallsBackToTrialVerdict() {
        JudgeLabel pass = JudgeCalibrationCalculator.extractJudgeLabel(
                "SCORED_PASS", List.of(outputPass(), judge("PASS")));
        assertThat(pass.decisive()).isTrue();
        assertThat(pass.judgePass()).isTrue();
        assertThat(pass.judgeVerdict()).isEqualTo("PASS");
        assertThat(pass.source()).isEqualTo(SOURCE_LLM_JUDGE);

        JudgeLabel fail = JudgeCalibrationCalculator.extractJudgeLabel(
                "SCORED_PASS", List.of(judge("FAIL"), outputPass()));
        assertThat(fail.decisive()).isTrue();
        assertThat(fail.judgePass()).isFalse();
        assertThat(fail.judgeVerdict()).isEqualTo("FAIL");
        assertThat(fail.source()).isEqualTo(SOURCE_LLM_JUDGE);

        // No judge result -> fall back to overall SCORED_PASS/SCORED_FAIL.
        JudgeLabel noJudge = JudgeCalibrationCalculator.extractJudgeLabel(
                "SCORED_FAIL", List.of(outputPass()));
        assertThat(noJudge.decisive()).isTrue();
        assertThat(noJudge.judgePass()).isFalse();
        assertThat(noJudge.judgeVerdict()).isEqualTo("SCORED_FAIL");
        assertThat(noJudge.source()).isEqualTo(SOURCE_TRIAL_VERDICT_FALLBACK);

        // Judge ERROR/SKIP is not a model fail; fall back to the trial verdict.
        JudgeLabel judgeError = JudgeCalibrationCalculator.extractJudgeLabel(
                "SCORED_PASS", List.of(judge("ERROR")));
        assertThat(judgeError.decisive()).isTrue();
        assertThat(judgeError.judgePass()).isTrue();
        assertThat(judgeError.judgeVerdict()).isEqualTo("SCORED_PASS");
        assertThat(judgeError.source()).isEqualTo(SOURCE_TRIAL_VERDICT_FALLBACK);

        JudgeLabel judgeSkip = JudgeCalibrationCalculator.extractJudgeLabel(
                "SCORED_FAIL", List.of(judge("SKIP")));
        assertThat(judgeSkip.judgePass()).isFalse();
        assertThat(judgeSkip.source()).isEqualTo(SOURCE_TRIAL_VERDICT_FALLBACK);
    }

    @Test
    void extractJudgeLabelHandlesMultipleJudgesAndNonDecisiveTrials() {
        JudgeLabel allPass = JudgeCalibrationCalculator.extractJudgeLabel(
                "SCORED_PASS", List.of(judge("PASS"), judge("PASS")));
        assertThat(allPass.decisive()).isTrue();
        assertThat(allPass.judgePass()).isTrue();
        assertThat(allPass.judgeVerdict()).isEqualTo("PASS");
        assertThat(allPass.source()).isEqualTo(SOURCE_LLM_JUDGE_AGGREGATE);

        JudgeLabel allFail = JudgeCalibrationCalculator.extractJudgeLabel(
                "SCORED_PASS", List.of(judge("FAIL"), judge("FAIL")));
        assertThat(allFail.judgePass()).isFalse();
        assertThat(allFail.source()).isEqualTo(SOURCE_LLM_JUDGE_AGGREGATE);

        JudgeLabel conflict = JudgeCalibrationCalculator.extractJudgeLabel(
                "SCORED_PASS", List.of(judge("PASS"), judge("FAIL")));
        assertThat(conflict.decisive()).isTrue();
        assertThat(conflict.judgePass()).isTrue();
        assertThat(conflict.judgeVerdict()).isEqualTo("SCORED_PASS");
        assertThat(conflict.source()).isEqualTo(SOURCE_TRIAL_VERDICT_MULTI_JUDGE);

        JudgeLabel mixedError = JudgeCalibrationCalculator.extractJudgeLabel(
                "SCORED_FAIL", List.of(judge("PASS"), judge("ERROR")));
        assertThat(mixedError.judgePass()).isFalse();
        assertThat(mixedError.source()).isEqualTo(SOURCE_TRIAL_VERDICT_MULTI_JUDGE);

        // Non PASS/FAIL trial verdicts are always excluded from the agreement denominator.
        JudgeLabel limit = JudgeCalibrationCalculator.extractJudgeLabel(
                "LIMIT", List.of(judge("PASS")));
        assertThat(limit.decisive()).isFalse();
        assertThat(limit.judgePass()).isNull();
        assertThat(limit.judgeVerdict()).isEqualTo("PASS");
        assertThat(limit.source()).isEqualTo(SOURCE_LLM_JUDGE);

        JudgeLabel unscored = JudgeCalibrationCalculator.extractJudgeLabel("UNSCORED", List.of());
        assertThat(unscored.decisive()).isFalse();
        assertThat(unscored.judgePass()).isNull();
        assertThat(unscored.judgeVerdict()).isEqualTo("UNSCORED");
        assertThat(unscored.source()).isEqualTo(SOURCE_NONE);
    }

    @Test
    void computeBuildsConfusionMatrixCoverageRatesAndExclusions() {
        List<TrialFact> trials = List.of(
                fact("t1", "SCORED_PASS", "math", "low", judge("PASS")),    // TP
                fact("t2", "SCORED_PASS", "math", "high", judge("PASS")),   // FP (human fail)
                fact("t3", "SCORED_FAIL", "math", "low", judge("FAIL")),   // FN (human pass)
                fact("t4", "SCORED_FAIL", "chat", "low", judge("FAIL")),   // TN
                fact("t5", "SCORED_FAIL", "chat", "high", outputPass()),   // fallback -> FAIL, TN
                fact("t6", "LIMIT", "chat", "low", judge("ERROR")),        // reviewed, non-decisive
                fact("t7", "SCORED_PASS", "math", "low", judge("PASS")));  // unreviewed
        Map<String, Boolean> human = new LinkedHashMap<>();
        human.put("t1", true);
        human.put("t2", false);
        human.put("t3", true);
        human.put("t4", false);
        human.put("t5", false);
        human.put("t6", true);

        CalibrationReport report = JudgeCalibrationCalculator.compute("suite-1", "run-1", trials, human);

        assertThat(report.suiteId()).isEqualTo("suite-1");
        assertThat(report.runId()).isEqualTo("run-1");
        assertThat(report.totalTrials()).isEqualTo(7);
        assertThat(report.totalScoredTrials()).isEqualTo(6);
        assertThat(report.nonDecisiveTrials()).isEqualTo(1);
        assertThat(report.reviewedCount()).isEqualTo(6);
        assertThat(report.reviewedScoredCount()).isEqualTo(5);
        assertThat(report.unreviewedCount()).isEqualTo(1);
        assertThat(report.unreviewedScoredCount()).isEqualTo(1);
        assertThat(report.decisiveReviewedCount()).isEqualTo(5);
        assertThat(report.excludedFromAgreementCount()).isEqualTo(1);
        assertThat(report.reviewedWithoutDecisiveJudgeCount()).isEqualTo(1);
        assertThat(report.coverage()).isCloseTo(5.0 / 6.0, within(1e-9));
        assertThat(report.totalCoverage()).isCloseTo(6.0 / 7.0, within(1e-9));

        ConfusionMatrix matrix = report.confusionMatrix();
        assertThat(matrix.truePositive()).isEqualTo(1);
        assertThat(matrix.trueNegative()).isEqualTo(2);
        assertThat(matrix.falsePositive()).isEqualTo(1);
        assertThat(matrix.falseNegative()).isEqualTo(1);
        assertThat(matrix.humanPassJudgePass()).isEqualTo(1);
        assertThat(matrix.humanFailJudgeFail()).isEqualTo(2);
        assertThat(matrix.humanFailJudgePass()).isEqualTo(1);
        assertThat(matrix.humanPassJudgeFail()).isEqualTo(1);
        assertThat(matrix.total()).isEqualTo(5);

        assertThat(report.agreementRate()).isCloseTo(0.6, within(1e-9));
        assertThat(report.humanPassRate()).isCloseTo(0.4, within(1e-9));
        assertThat(report.judgePassRate()).isCloseTo(0.4, within(1e-9));
        assertThat(report.cohenKappa()).isCloseTo(0.08 / 0.48, within(1e-9));
        assertThat(report.judgeSourceCounts())
                .containsEntry(SOURCE_LLM_JUDGE, 4)
                .containsEntry(SOURCE_TRIAL_VERDICT_FALLBACK, 1);
        assertThat(report.generatedAt()).isNotNull();
    }

    @Test
    void computeHandlesSingleClassDegenerateKappaAndEmptyPopulations() {
        List<TrialFact> allPass = List.of(
                fact("t1", "SCORED_PASS", "a", "low", judge("PASS")),
                fact("t2", "SCORED_PASS", "a", "low", judge("PASS")));
        Map<String, Boolean> human = Map.of("t1", true, "t2", true);
        CalibrationReport report = JudgeCalibrationCalculator.compute("s", "r", allPass, human);
        assertThat(report.agreementRate()).isCloseTo(1.0, within(1e-9));
        assertThat(report.cohenKappa()).isNull();

        CalibrationReport empty = JudgeCalibrationCalculator.compute("s", null, List.of(), Map.of());
        assertThat(empty.totalTrials()).isZero();
        assertThat(empty.totalScoredTrials()).isZero();
        assertThat(empty.reviewedCount()).isZero();
        assertThat(empty.coverage()).isNull();
        assertThat(empty.totalCoverage()).isNull();
        assertThat(empty.agreementRate()).isNull();
        assertThat(empty.cohenKappa()).isNull();
        assertThat(empty.humanPassRate()).isNull();
        assertThat(empty.judgePassRate()).isNull();
        assertThat(empty.confusionMatrix().total()).isZero();

        CalibrationReport onlyNonDecisive = JudgeCalibrationCalculator.compute("s", "r",
                List.of(fact("t1", "ERROR", "a", "low")), Map.of("t1", true));
        assertThat(onlyNonDecisive.totalScoredTrials()).isZero();
        assertThat(onlyNonDecisive.nonDecisiveTrials()).isEqualTo(1);
        assertThat(onlyNonDecisive.reviewedCount()).isEqualTo(1);
        assertThat(onlyNonDecisive.reviewedScoredCount()).isZero();
        assertThat(onlyNonDecisive.coverage()).isNull();
        assertThat(onlyNonDecisive.decisiveReviewedCount()).isZero();
        assertThat(onlyNonDecisive.agreementRate()).isNull();
        assertThat(onlyNonDecisive.cohenKappa()).isNull();
    }

    @Test
    void computeBuildsCategoryAndRiskSlices() {
        List<TrialFact> trials = List.of(
                fact("t1", "SCORED_PASS", "math", "high", judge("PASS")),
                fact("t2", "SCORED_FAIL", "math", "low", judge("FAIL")),
                fact("t3", "SCORED_PASS", null, null, judge("PASS")));
        Map<String, Boolean> human = Map.of("t1", true, "t2", false, "t3", false);

        CalibrationReport report = JudgeCalibrationCalculator.compute("s", "r", trials, human);
        assertThat(report.byCategory()).extracting(CalibrationSlice::value)
                .containsExactly("math", "uncategorized");
        CalibrationSlice math = report.byCategory().get(0);
        assertThat(math.dimension()).isEqualTo("category");
        assertThat(math.totalTrials()).isEqualTo(2);
        assertThat(math.decisiveReviewedCount()).isEqualTo(2);
        assertThat(math.agreementRate()).isCloseTo(1.0, within(1e-9));
        assertThat(math.cohenKappa()).isCloseTo(1.0, within(1e-9));

        assertThat(report.byRisk()).extracting(CalibrationSlice::value)
                .containsExactly("high", "low", "unspecified");
        CalibrationSlice high = report.byRisk().get(0);
        assertThat(high.totalTrials()).isEqualTo(1);
        assertThat(high.agreementRate()).isCloseTo(1.0, within(1e-9));
        CalibrationSlice unspecified = report.byRisk().get(2);
        assertThat(unspecified.confusionMatrix().falsePositive()).isEqualTo(1);
        assertThat(unspecified.agreementRate()).isCloseTo(0.0, within(1e-9));
    }
}
