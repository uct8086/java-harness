package uct8086.ai.eval.runner;

import uct8086.ai.eval.model.TrialEvidence;

import java.util.List;

/** Raw solver execution result before grading (evidence collection output). */
public record TrialExecution(
        Status status,
        List<TrialEvidence.TurnEvidence> turns,
        String finalOutput,
        List<TrialEvidence.ToolCallEvidence> toolCalls,
        long inputTokens,
        long outputTokens,
        long totalTokens,
        double cost,
        long durationMs,
        String sessionId,
        List<String> traceIds,
        String errorMessage,
        int retryCount
) {
    public enum Status {
        OK,
        ERROR,
        LIMIT
    }

    public TrialExecution {
        status = status == null ? Status.ERROR : status;
        turns = turns == null ? List.of() : List.copyOf(turns);
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        traceIds = traceIds == null ? List.of() : List.copyOf(traceIds);
    }

    public static TrialExecution error(String errorMessage, List<TrialEvidence.TurnEvidence> turns,
                                       String sessionId, List<String> traceIds, long durationMs) {
        return new TrialExecution(Status.ERROR, turns, null, List.of(), 0, 0, 0, 0.0,
                durationMs, sessionId, traceIds, errorMessage, 0);
    }

    public static TrialExecution limit(String errorMessage, List<TrialEvidence.TurnEvidence> turns,
                                       String sessionId, List<String> traceIds, long durationMs) {
        return new TrialExecution(Status.LIMIT, turns, null, List.of(), 0, 0, 0, 0.0,
                durationMs, sessionId, traceIds, errorMessage, 0);
    }
}
