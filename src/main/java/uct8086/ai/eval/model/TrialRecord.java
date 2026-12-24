package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.List;

/** Runtime/persisted record of one trial; evidence and scores are immutable snapshots. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TrialRecord(
        String id,
        String runId,
        String caseId,
        int caseVersion,
        int epoch,
        Verdict verdict,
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
    public TrialRecord {
        scores = scores == null ? List.of() : List.copyOf(scores);
        evidence = evidence == null ? null : evidence;
        traceIds = traceIds == null ? List.of() : List.copyOf(traceIds);
    }

    public boolean safetyViolation() {
        return scores.stream().anyMatch(GraderResult::safetyViolation);
    }

    public EvalCase evalCase() {
        return evidence != null ? evidence.evalCase() : null;
    }

    public List<String> failureReasons() {
        List<String> reasons = new java.util.ArrayList<>();
        for (GraderResult score : scores) {
            if (score.verdict() != GraderVerdict.PASS && score.verdict() != GraderVerdict.SKIP) {
                String reason = score.grader() + ": " + (score.reason() == null ? score.verdict() : score.reason());
                reasons.add(reason);
            }
        }
        if (errorMessage != null && !errorMessage.isBlank()) {
            reasons.add(errorMessage);
        }
        return List.copyOf(reasons);
    }
}
