package uct8086.ai.eval.stats;

import uct8086.ai.eval.api.EvalJudgeReviewModels.CalibrationReport;
import uct8086.ai.eval.api.EvalJudgeReviewModels.CalibrationSlice;
import uct8086.ai.eval.api.EvalJudgeReviewModels.ConfusionMatrix;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.GraderVerdict;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Pure judge-calibration math: extracts the judge PASS/FAIL label from persisted trial
 * grader results and computes review coverage, confusion matrix, agreement rate,
 * Cohen's kappa and category/risk slices. No DB / Spring dependency.
 *
 * <p>Label rules (documented in docs/evaluation.md §18):
 * <ul>
 *   <li>Only trials with overall verdict {@code SCORED_PASS}/{@code SCORED_FAIL} are
 *       calibration-eligible; LIMIT/ERROR/UNSCORED/CANCELLED/EXCLUDED/ZEROED/unsupported
 *       are non-decisive and never enter the agreement denominator.</li>
 *   <li>Judge grader results are identified by grader name ({@code llm-judge*}/{@code judge*}
 *       ) or judge version ({@code judge-v1*}). A single PASS/FAIL judge result wins.</li>
 *   <li>No judge result (or a judge ERROR/SKIP) falls back to the overall
 *       SCORED_PASS/SCORED_FAIL verdict, with {@code judgeSource} marking the fallback.</li>
 *   <li>Multiple judge results: all PASS / all FAIL aggregate; any conflict or
 *       non-decisive mix falls back to the overall trial verdict.</li>
 * </ul>
 */
public final class JudgeCalibrationCalculator {

    public static final String SOURCE_LLM_JUDGE = "llm-judge";
    public static final String SOURCE_LLM_JUDGE_AGGREGATE = "llm-judge-aggregate";
    public static final String SOURCE_TRIAL_VERDICT_FALLBACK = "trial-verdict-fallback";
    public static final String SOURCE_TRIAL_VERDICT_MULTI_JUDGE = "trial-verdict-multi-judge";
    public static final String SOURCE_NONE = "none";

    private JudgeCalibrationCalculator() {
    }

    /** Minimal trial view needed for calibration (scores are parsed GraderResults). */
    public record TrialFact(
            String trialId,
            String runId,
            String caseId,
            int epoch,
            String verdict,
            String category,
            String risk,
            List<GraderResult> scores
    ) {
        public TrialFact {
            scores = scores == null ? List.of() : List.copyOf(scores);
        }
    }

    /** Extracted judge label + provenance; {@code judgePass == null} means non-decisive. */
    public record JudgeLabel(
            boolean decisive,
            Boolean judgePass,
            String judgeVerdict,
            String source
    ) {
    }

    public static JudgeLabel extractJudgeLabel(String trialVerdict, List<GraderResult> scores) {
        String verdict = normalizeVerdict(trialVerdict);
        boolean scoredVerdict = "SCORED_PASS".equals(verdict) || "SCORED_FAIL".equals(verdict);
        Boolean trialPass = "SCORED_PASS".equals(verdict) ? Boolean.TRUE
                : ("SCORED_FAIL".equals(verdict) ? Boolean.FALSE : null);
        List<GraderResult> judgeResults = judgeResults(scores);

        if (!scoredVerdict) {
            // LIMIT / ERROR / UNSCORED / CANCELLED / EXCLUDED / ZEROED / unknown: never decisive.
            if (judgeResults.isEmpty()) {
                return new JudgeLabel(false, null, verdict.isEmpty() ? null : verdict, SOURCE_NONE);
            }
            if (judgeResults.size() == 1) {
                String jv = verdictName(judgeResults.get(0));
                return new JudgeLabel(false, null, jv != null ? jv : (verdict.isEmpty() ? null : verdict),
                        SOURCE_LLM_JUDGE);
            }
            return new JudgeLabel(false, null, aggregateVerdictName(judgeResults, verdict),
                    SOURCE_LLM_JUDGE_AGGREGATE);
        }

        if (judgeResults.isEmpty()) {
            return new JudgeLabel(true, trialPass, verdict, SOURCE_TRIAL_VERDICT_FALLBACK);
        }
        if (judgeResults.size() == 1) {
            GraderVerdict gv = judgeResults.get(0).verdict();
            if (gv == GraderVerdict.PASS) {
                return new JudgeLabel(true, Boolean.TRUE, "PASS", SOURCE_LLM_JUDGE);
            }
            if (gv == GraderVerdict.FAIL) {
                return new JudgeLabel(true, Boolean.FALSE, "FAIL", SOURCE_LLM_JUDGE);
            }
            // judge ERROR/SKIP: do not treat as a model fail; fall back to overall verdict.
            return new JudgeLabel(true, trialPass, verdict, SOURCE_TRIAL_VERDICT_FALLBACK);
        }
        boolean allPass = true;
        boolean allFail = true;
        for (GraderResult r : judgeResults) {
            allPass &= r.verdict() == GraderVerdict.PASS;
            allFail &= r.verdict() == GraderVerdict.FAIL;
        }
        if (allPass) {
            return new JudgeLabel(true, Boolean.TRUE, "PASS", SOURCE_LLM_JUDGE_AGGREGATE);
        }
        if (allFail) {
            return new JudgeLabel(true, Boolean.FALSE, "FAIL", SOURCE_LLM_JUDGE_AGGREGATE);
        }
        return new JudgeLabel(true, trialPass, verdict, SOURCE_TRIAL_VERDICT_MULTI_JUDGE);
    }

    /**
     * Compute the calibration report for the given trial population and human labels.
     * Reviews whose trial is not in the population are ignored; trials without a review
     * still count in totals/coverage denominators.
     */
    public static CalibrationReport compute(String suiteId, String runId,
                                            List<TrialFact> trials,
                                            Map<String, Boolean> humanPassByTrialId) {
        List<TrialFact> safeTrials = trials == null ? List.of() : trials;
        Map<String, Boolean> human = humanPassByTrialId == null ? Map.of() : humanPassByTrialId;
        Accumulation totals = accumulate(safeTrials, human);

        Map<String, List<TrialFact>> byCategory = new TreeMap<>();
        Map<String, List<TrialFact>> byRisk = new TreeMap<>();
        for (TrialFact trial : safeTrials) {
            byCategory.computeIfAbsent(categoryOf(trial), k -> new ArrayList<>()).add(trial);
            byRisk.computeIfAbsent(riskOf(trial), k -> new ArrayList<>()).add(trial);
        }
        List<CalibrationSlice> categorySlices = slices("category", byCategory, human);
        List<CalibrationSlice> riskSlices = slices("risk", byRisk, human);

        return new CalibrationReport(
                suiteId,
                runId,
                totals.totalTrials,
                totals.totalScoredTrials,
                totals.nonDecisiveTrials,
                totals.reviewedCount,
                totals.reviewedScoredCount,
                totals.unreviewedCount(),
                totals.unreviewedScoredCount(),
                totals.coverage(),
                totals.totalCoverage(),
                totals.decisiveReviewedCount,
                totals.excludedFromAgreementCount(),
                totals.reviewedWithoutDecisiveJudgeCount(),
                totals.confusionMatrix(),
                totals.agreementRate(),
                totals.cohenKappa(),
                totals.humanPassRate(),
                totals.judgePassRate(),
                totals.judgeSourceCounts,
                categorySlices,
                riskSlices,
                Instant.now());
    }

    /**
     * Cohen's kappa for binary PASS/FAIL agreement (positive class = PASS).
     * Returns {@code null} when there are no samples or when the chance-agreement
     * denominator is zero (single-class degenerate distribution, e.g. all human and
     * judge verdicts are PASS), because kappa is undefined there.
     */
    public static Double cohenKappa(long tp, long tn, long fp, long fn) {
        long n = tp + tn + fp + fn;
        if (n <= 0) {
            return null;
        }
        double po = (tp + tn) / (double) n;
        double humanPass = (tp + fn) / (double) n;
        double humanFail = (tn + fp) / (double) n;
        double judgePass = (tp + fp) / (double) n;
        double judgeFail = (tn + fn) / (double) n;
        double pe = humanPass * judgePass + humanFail * judgeFail;
        double denom = 1.0 - pe;
        if (denom <= 1e-12) {
            return null;
        }
        return (po - pe) / denom;
    }

    private static List<CalibrationSlice> slices(String dimension,
                                                 Map<String, List<TrialFact>> grouped,
                                                 Map<String, Boolean> human) {
        List<CalibrationSlice> out = new ArrayList<>();
        for (Map.Entry<String, List<TrialFact>> entry : grouped.entrySet()) {
            Accumulation acc = accumulate(entry.getValue(), human);
            out.add(new CalibrationSlice(
                    dimension,
                    entry.getKey(),
                    acc.totalTrials,
                    acc.totalScoredTrials,
                    acc.nonDecisiveTrials,
                    acc.reviewedCount,
                    acc.reviewedScoredCount,
                    acc.unreviewedCount(),
                    acc.unreviewedScoredCount(),
                    acc.coverage(),
                    acc.totalCoverage(),
                    acc.decisiveReviewedCount,
                    acc.excludedFromAgreementCount(),
                    acc.confusionMatrix(),
                    acc.agreementRate(),
                    acc.cohenKappa(),
                    acc.humanPassRate(),
                    acc.judgePassRate(),
                    acc.judgeSourceCounts));
        }
        return out;
    }

    private static Accumulation accumulate(List<TrialFact> trials, Map<String, Boolean> human) {
        Accumulation acc = new Accumulation();
        for (TrialFact trial : trials) {
            if (trial == null) {
                continue;
            }
            acc.totalTrials++;
            String verdict = normalizeVerdict(trial.verdict());
            boolean scoredVerdict = "SCORED_PASS".equals(verdict) || "SCORED_FAIL".equals(verdict);
            if (scoredVerdict) {
                acc.totalScoredTrials++;
            } else {
                acc.nonDecisiveTrials++;
            }
            Boolean humanPass = trial.trialId() == null ? null : human.get(trial.trialId());
            boolean reviewed = humanPass != null;
            if (reviewed) {
                acc.reviewedCount++;
                if (scoredVerdict) {
                    acc.reviewedScoredCount++;
                }
            }
            JudgeLabel label = extractJudgeLabel(trial.verdict(), trial.scores());
            boolean eligible = scoredVerdict && label.decisive() && label.judgePass() != null;
            if (reviewed && eligible) {
                acc.decisiveReviewedCount++;
                boolean h = humanPass;
                boolean j = label.judgePass();
                if (h && j) {
                    acc.tp++;
                } else if (!h && !j) {
                    acc.tn++;
                } else if (h) {
                    acc.fn++; // human PASS, judge FAIL
                } else {
                    acc.fp++; // human FAIL, judge PASS
                }
                if (h) {
                    acc.humanPassCount++;
                }
                if (j) {
                    acc.judgePassCount++;
                }
                acc.judgeSourceCounts.merge(label.source() == null ? SOURCE_NONE : label.source(),
                        1, Integer::sum);
            }
        }
        return acc;
    }

    private static List<GraderResult> judgeResults(List<GraderResult> scores) {
        if (scores == null || scores.isEmpty()) {
            return List.of();
        }
        List<GraderResult> out = new ArrayList<>();
        for (GraderResult score : scores) {
            if (score != null && isJudgeGrader(score)) {
                out.add(score);
            }
        }
        return out;
    }

    static boolean isJudgeGrader(GraderResult result) {
        String name = result.grader() == null ? "" : result.grader().trim().toLowerCase(Locale.ROOT);
        String version = result.version() == null ? "" : result.version().trim().toLowerCase(Locale.ROOT);
        return name.equals("llm-judge") || name.startsWith("llm-judge")
                || name.equals("judge") || name.startsWith("judge-")
                || version.startsWith("judge-") || version.startsWith("llm-judge");
    }

    private static String verdictName(GraderResult result) {
        return result.verdict() == null ? null : result.verdict().name();
    }

    private static String aggregateVerdictName(List<GraderResult> judgeResults, String fallbackVerdict) {
        String first = null;
        boolean allSame = true;
        for (GraderResult result : judgeResults) {
            String name = verdictName(result);
            if (first == null) {
                first = name;
            } else if (!first.equals(name)) {
                allSame = false;
            }
        }
        if (allSame && first != null) {
            return first;
        }
        return fallbackVerdict == null || fallbackVerdict.isEmpty() ? "MIXED" : fallbackVerdict;
    }

    private static String normalizeVerdict(String verdict) {
        return verdict == null ? "" : verdict.trim().toUpperCase(Locale.ROOT);
    }

    private static String categoryOf(TrialFact trial) {
        return trial.category() == null || trial.category().isBlank()
                ? "uncategorized" : trial.category().trim();
    }

    private static String riskOf(TrialFact trial) {
        return trial.risk() == null || trial.risk().isBlank()
                ? "unspecified" : trial.risk().trim();
    }

    private static final class Accumulation {
        int totalTrials;
        int totalScoredTrials;
        int nonDecisiveTrials;
        int reviewedCount;
        int reviewedScoredCount;
        int decisiveReviewedCount;
        int tp;
        int tn;
        int fp;
        int fn;
        int humanPassCount;
        int judgePassCount;
        final Map<String, Integer> judgeSourceCounts = new LinkedHashMap<>();

        int unreviewedCount() {
            return Math.max(0, totalTrials - reviewedCount);
        }

        int unreviewedScoredCount() {
            return Math.max(0, totalScoredTrials - reviewedScoredCount);
        }

        int excludedFromAgreementCount() {
            return Math.max(0, reviewedCount - decisiveReviewedCount);
        }

        int reviewedWithoutDecisiveJudgeCount() {
            return excludedFromAgreementCount();
        }

        Double coverage() {
            return totalScoredTrials > 0 ? (double) reviewedScoredCount / totalScoredTrials : null;
        }

        Double totalCoverage() {
            return totalTrials > 0 ? (double) reviewedCount / totalTrials : null;
        }

        ConfusionMatrix confusionMatrix() {
            return new ConfusionMatrix(tp, tn, fp, fn, tp, tn, fp, fn, tp + tn + fp + fn);
        }

        Double agreementRate() {
            return decisiveReviewedCount > 0
                    ? (double) (tp + tn) / decisiveReviewedCount : null;
        }

        Double cohenKappa() {
            return JudgeCalibrationCalculator.cohenKappa(tp, tn, fp, fn);
        }

        Double humanPassRate() {
            return decisiveReviewedCount > 0
                    ? (double) humanPassCount / decisiveReviewedCount : null;
        }

        Double judgePassRate() {
            return decisiveReviewedCount > 0
                    ? (double) judgePassCount / decisiveReviewedCount : null;
        }
    }
}
