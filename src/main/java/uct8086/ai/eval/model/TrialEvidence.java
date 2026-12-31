package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import uct8086.ai.rag.context.RagCitation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable per-trial evidence snapshot (the input to deterministic scorers and to
 * offline rescoring). Four evidence categories are represented: Trace events,
 * Final Output, Operational Metrics and Outcome (workspace file final state + read-only
 * DB query results; null when the case declares no {@code assertions.outcome}).
 * {@code fixture} records fixture seed/cleanup audit when a case/suite declares fixtures.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TrialEvidence(
        String caseId,
        int caseVersion,
        int epoch,
        String sessionId,
        Long userId,
        EvalCase evalCase,
        List<TurnEvidence> turns,
        List<TranscriptMessage> transcript,
        String finalOutput,
        long totalDurationMs,
        long inputTokens,
        long outputTokens,
        long totalTokens,
        double cost,
        List<ToolCallEvidence> toolCalls,
        List<String> traceIds,
        OutcomeEvidence outcome,
        FixtureEvidence fixture
) {
    public TrialEvidence {
        turns = turns == null ? List.of() : List.copyOf(turns);
        transcript = transcript == null ? List.of() : List.copyOf(transcript);
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        traceIds = traceIds == null ? List.of() : List.copyOf(traceIds);
    }

    /** Backward-compatible constructor (pre-fixture evidence): fixture=null. */
    public TrialEvidence(String caseId, int caseVersion, int epoch, String sessionId, Long userId,
                         EvalCase evalCase, List<TurnEvidence> turns,
                         List<TranscriptMessage> transcript, String finalOutput,
                         long totalDurationMs, long inputTokens, long outputTokens,
                         long totalTokens, double cost, List<ToolCallEvidence> toolCalls,
                         List<String> traceIds, OutcomeEvidence outcome) {
        this(caseId, caseVersion, epoch, sessionId, userId, evalCase, turns, transcript,
                finalOutput, totalDurationMs, inputTokens, outputTokens, totalTokens, cost,
                toolCalls, traceIds, outcome, null);
    }

    public boolean hasUnsupportedOutcome() {
        return evalCase != null && evalCase.unsupported();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TurnEvidence(
            String userMessage,
            String additionalContext,
            String resolvedQuery,
            String retrievalQuery,
            String retrievalQueryFromTrace,
            String output,
            boolean success,
            String error,
            ClarificationEvidence clarification,
            List<RagCitation> citations,
            int turns,
            List<ToolCallEvidence> toolCalls,
            TokenUsageEvidence tokenUsage,
            double cost,
            String traceId,
            List<TraceEventEvidence> traceEvents,
            long durationMs
    ) {
        public TurnEvidence {
            citations = citations == null ? List.of() : List.copyOf(citations);
            toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
            traceEvents = traceEvents == null ? List.of() : List.copyOf(traceEvents);
            tokenUsage = tokenUsage == null ? TokenUsageEvidence.ZERO : tokenUsage;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ToolCallEvidence(
            String toolName,
            String arguments,
            String result,
            boolean isError,
            long durationMs
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TraceEventEvidence(
            String stage,
            String name,
            String status,
            Long durationMs,
            Map<String, Object> attributes
    ) {
        public TraceEventEvidence {
            attributes = attributes == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TokenUsageEvidence(
            long inputTokens,
            long outputTokens,
            long totalTokens,
            double cost
    ) {
        public static final TokenUsageEvidence ZERO = new TokenUsageEvidence(0, 0, 0, 0.0);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ClarificationEvidence(String question, String reason) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TranscriptMessage(String role, String content) {
    }

    /** Aggregate helper for turning per-turn arrays into a top-level tool call list. */
    public static List<ToolCallEvidence> aggregateToolCalls(List<TurnEvidence> turns) {
        List<ToolCallEvidence> all = new ArrayList<>();
        if (turns != null) {
            for (TurnEvidence turn : turns) {
                if (turn != null && turn.toolCalls() != null) {
                    all.addAll(turn.toolCalls());
                }
            }
        }
        return List.copyOf(all);
    }
}
