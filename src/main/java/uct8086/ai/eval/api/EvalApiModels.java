package uct8086.ai.eval.api;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import uct8086.ai.eval.model.BaselineComparison;
import uct8086.ai.eval.model.ConfidenceInterval;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalSuite;
import uct8086.ai.eval.model.GateConfigPatch;
import uct8086.ai.eval.model.GateResult;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.GraderVerdict;
import uct8086.ai.eval.model.KStats;
import uct8086.ai.eval.model.RunCounts;
import uct8086.ai.eval.model.RunManifest;
import uct8086.ai.eval.model.RunMetrics;
import uct8086.ai.eval.model.SafetyStats;
import uct8086.ai.eval.model.SliceMetrics;
import uct8086.ai.eval.model.TrialEvidence;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Stable REST DTO contract for the evaluation API (frontend-facing, no internal entities). */
public final class EvalApiModels {

    private EvalApiModels() {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SuiteSummary(
            String id,
            String name,
            int version,
            String description,
            int caseCount,
            List<String> categories,
            List<String> risks,
            String hash,
            boolean valid,
            List<String> errors,
            String source,
            int customCaseCount,
            List<String> customCaseIds
    ) {
    }

    /** GET /api/eval/suites/{id} returns the suite definition; this wrapper keeps a stable field set. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SuiteDetail(
            String id,
            String name,
            int version,
            String description,
            List<EvalCase> cases,
            String hash,
            boolean valid,
            List<String> errors,
            String source,
            int customCaseCount,
            List<String> customCaseIds
    ) {
        public static SuiteDetail from(EvalSuite suite) {
            return new SuiteDetail(suite.id(), suite.name(), suite.version(), suite.description(),
                    suite.cases(), suite.hash(), suite.valid(), suite.errors(), suite.source(),
                    suite.customCaseCount(), suite.customCaseIds());
        }
    }

    // ========== B1: production-failure backfill drafts & custom cases ==========

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EvalCaseDraftRequest(String trialId, String traceId, String sessionId) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DraftRedaction(Map<String, Integer> counts, int total) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DraftSource(
            String type,
            String trialId,
            String traceId,
            String sessionId,
            String observedVerdict,
            boolean observedClarification,
            List<String> observedTools,
            String observedResolvedQuery,
            boolean truncated
    ) {
        public DraftSource {
            observedTools = observedTools == null ? List.of() : List.copyOf(observedTools);
        }
    }

    /** Response of POST /api/eval/cases/draft; {@code case} is a saveable EvalCase structure. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EvalCaseDraft(
            String suggestedSuiteId,
            @JsonProperty("case") EvalCase caseDef,
            DraftRedaction redaction,
            DraftSource source
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SaveCustomCaseRequest(
            String suiteId,
            @JsonProperty("case") @JsonAlias("caseDef") EvalCase caseDef,
            String sourceTraceId,
            String sourceSessionId,
            String sourceTrialId,
            Boolean overwrite
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CustomCaseView(
            String suiteId,
            String caseId,
            int version,
            boolean enabled,
            String sourceTraceId,
            String sourceSessionId,
            String sourceTrialId,
            Long createdBy,
            Instant createdAt,
            Instant updatedAt,
            @JsonProperty("case") @JsonAlias("caseDef") EvalCase caseDef
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DeleteCaseResponse(boolean deleted) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RunSummary(
            String id,
            String suiteId,
            int suiteVersion,
            String suiteHash,
            String name,
            String note,
            String status,
            int epochs,
            int plannedTrials,
            Long createdBy,
            String baselineRunId,
            String errorMessage,
            RunCounts counts,
            Double passAt1,
            Double coverage,
            Boolean gatePassed,
            Instant createdAt,
            Instant startedAt,
            Instant finishedAt,
            String experimentId,
            String experimentName,
            String variantName
    ) {
        /** Backward-compatible constructor (pre A/B experiment fields). */
        public RunSummary(String id, String suiteId, int suiteVersion, String suiteHash,
                          String name, String note, String status, int epochs, int plannedTrials,
                          Long createdBy, String baselineRunId, String errorMessage,
                          RunCounts counts, Double passAt1, Double coverage, Boolean gatePassed,
                          Instant createdAt, Instant startedAt, Instant finishedAt) {
            this(id, suiteId, suiteVersion, suiteHash, name, note, status, epochs, plannedTrials,
                    createdBy, baselineRunId, errorMessage, counts, passAt1, coverage, gatePassed,
                    createdAt, startedAt, finishedAt, null, null, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RunDetail(
            RunSummary run,
            RunManifest manifest,
            RunMetrics metrics,
            List<SliceMetrics> slices,
            GateResult gate,
            BaselineComparison baselineComparison
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ScoreSummary(
            String grader,
            String version,
            boolean required,
            GraderVerdict verdict,
            double score,
            String reason,
            boolean safetyViolation
    ) {
        public static ScoreSummary from(GraderResult r) {
            return new ScoreSummary(r.grader(), r.version(), r.required(), r.verdict(),
                    r.score(), r.reason(), r.safetyViolation());
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TrialSummary(
            String id,
            String runId,
            String caseId,
            int caseVersion,
            int epoch,
            String verdict,
            Long durationMs,
            Long inputTokens,
            Long outputTokens,
            Long totalTokens,
            Double cost,
            String resolvedQuery,
            String errorMessage,
            boolean safetyViolation,
            List<String> failureReasons,
            List<ScoreSummary> scores,
            Instant createdAt
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TrialDetail(
            String id,
            String runId,
            String caseId,
            int caseVersion,
            int epoch,
            String verdict,
            List<GraderResult> scores,
            TrialEvidence evidence,
            List<String> traceIds,
            String sessionId,
            String resolvedQuery,
            String finalOutput,
            long inputTokens,
            long outputTokens,
            long totalTokens,
            double cost,
            long durationMs,
            String errorMessage,
            Instant startedAt,
            Instant finishedAt,
            int retryCount,
            Instant createdAt
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CancelRequest(String reason) {
    }

    // ========== P2 phase A: A/B experiments (multi-variant parallel runs) ==========

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ExperimentVariant(
            String name,
            String agentModel,
            String judgeModel,
            Double temperature,
            String systemPromptSuffix,
            String promptVariant,
            String note
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ExperimentRequest(
            String name,
            String suiteId,
            Integer epochs,
            String note,
            GateConfigPatch gateOverrides,
            String baselineRunId,
            List<ExperimentVariant> variants
    ) {
        public ExperimentRequest {
            variants = variants == null ? List.of() : List.copyOf(variants);
        }
    }

    /** One variant run inside an A/B experiment (summary + metrics + gate + baseline deltas). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ExperimentRun(
            String runId,
            String variantName,
            ExperimentVariant variant,
            String status,
            RunSummary run,
            RunMetrics metrics,
            List<SliceMetrics> slices,
            GateResult gate,
            BaselineComparison baselineComparison
    ) {
        public ExperimentRun {
            slices = slices == null ? List.of() : List.copyOf(slices);
        }
    }

    /** GET/POST /api/eval/experiments response: experiment metadata + per-variant runs. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ExperimentView(
            String experimentId,
            String name,
            String suiteId,
            int epochs,
            String note,
            String baselineRunId,
            Instant createdAt,
            String status,
            List<ExperimentRun> runs
    ) {
        public ExperimentView {
            runs = runs == null ? List.of() : List.copyOf(runs);
        }
    }

    /** GET /api/eval/experiments list item. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ExperimentSummary(
            String experimentId,
            String name,
            String suiteId,
            String status,
            int runCount,
            Instant createdAt
    ) {
    }

    // Re-exported helper record names for documentation/tests.
    public record MetricDetails(RunCounts counts, Double passAt1, int eligibleCases, int skippedCases,
                                ConfidenceInterval passAt1BootstrapCi, Double trialPassRate,
                                ConfidenceInterval trialPassRateWilsonCi, KStats passAtK, KStats passHatK,
                                SafetyStats safety) {
    }
}
