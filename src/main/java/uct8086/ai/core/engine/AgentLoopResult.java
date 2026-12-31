package uct8086.ai.core.engine;

import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.rag.context.RagCitation;
import java.util.List;

/**
 * Result of an agent loop execution.
 * Contains the final response, turn count, tool call history, and cost.
 *
 * <p>When the query rewriter needs a clarification before running the model, the
 * result is still a successful loop result: {@code response} carries the
 * clarification question, {@code turns}/{@code toolCalls} are empty and
 * {@code tokenUsage} is zero. The structured clarification is exposed through the
 * additive {@code pendingClarify} field so older clients that only read
 * {@code response}/{@code success} keep working.
 */
public record AgentLoopResult(
        String response,
        int turns,
        List<ToolCallRecord> toolCalls,
        TokenUsage tokenUsage,
        boolean success,
        String error,
        Clarification pendingClarify,
        List<RagCitation> citations
) {
    public AgentLoopResult {
        citations = citations == null ? List.of() : List.copyOf(citations);
    }

    /**
     * Backward-compatible constructor for the original six-field result
     * (no pending clarification, no citations).
     */
    public AgentLoopResult(String response, int turns, List<ToolCallRecord> toolCalls,
                           TokenUsage tokenUsage, boolean success, String error) {
        this(response, turns, toolCalls, tokenUsage, success, error, null, List.of());
    }

    /**
     * Backward-compatible constructor for the seven-field result
     * (no citations).
     */
    public AgentLoopResult(String response, int turns, List<ToolCallRecord> toolCalls,
                           TokenUsage tokenUsage, boolean success, String error,
                           Clarification pendingClarify) {
        this(response, turns, toolCalls, tokenUsage, success, error, pendingClarify, List.of());
    }

    public static AgentLoopResult success(String response, int turns, List<ToolCallRecord> toolCalls, TokenUsage usage) {
        return new AgentLoopResult(response, turns, toolCalls, usage, true, null, null, List.of());
    }

    public static AgentLoopResult success(String response, int turns, List<ToolCallRecord> toolCalls,
                                          TokenUsage usage, List<RagCitation> citations) {
        return new AgentLoopResult(response, turns, toolCalls, usage, true, null, null, citations);
    }

    public static AgentLoopResult failure(String error, int turns, List<ToolCallRecord> toolCalls, TokenUsage usage) {
        return new AgentLoopResult(null, turns, toolCalls, usage, false, error, null, List.of());
    }

    public static AgentLoopResult failure(String error, int turns, List<ToolCallRecord> toolCalls,
                                          TokenUsage usage, List<RagCitation> citations) {
        return new AgentLoopResult(null, turns, toolCalls, usage, false, error, null, citations);
    }

    /**
     * Request stopped by a hard limit (max-turns / max-tool-calls / token or cost
     * budget). Not successful, but any text generated before the limit is preserved in
     * {@code response} together with usage/cost and tool-call records.
     */
    public static AgentLoopResult limit(String partialResponse, String error, int turns,
                                        List<ToolCallRecord> toolCalls, TokenUsage usage,
                                        List<RagCitation> citations) {
        return new AgentLoopResult(partialResponse, turns, toolCalls, usage,
                false, error, null, citations);
    }

    /**
     * Successful short-circuit result asking the user for clarification instead of
     * invoking the model. No tokens are consumed and the question is also persisted
     * as an assistant message in the session history.
     */
    public static AgentLoopResult clarification(String question, String reason, List<String> options) {
        return new AgentLoopResult(
                question,
                0,
                List.of(),
                new TokenUsage(),
                true,
                null,
                new Clarification(question, reason, options),
                List.of());
    }

    /**
     * Structured clarification raised by the query rewriter.
     *
     * @param question clarification question to show to the user
     * @param reason   short machine-readable reason (e.g. {@code missing_context})
     * @param options  optional suggested answers (empty for now; reserved for extension)
     */
    public record Clarification(String question, String reason, List<String> options) {
        public Clarification {
            options = options == null ? List.of() : List.copyOf(options);
        }

        public static Clarification of(String question, String reason) {
            return new Clarification(question, reason, List.of());
        }
    }

    /**
     * Record of a single tool call within the agent loop.
     */
    public record ToolCallRecord(
            String toolName,
            String arguments,
            String result,
            boolean isError,
            long durationMs
    ) {}
}
