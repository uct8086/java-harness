package uct8086.ai.core.engine;

/**
 * SSE event pushed to the frontend during streaming agent execution.
 *
 * <p>Event types:
 * <ul>
 *   <li>{@code session} — session created/reused (carries sessionId)</li>
 *   <li>{@code turn} — agent loop turn started (carries turn number)</li>
 *   <li>{@code tool} — a tool was called (carries tool name + result summary)</li>
 *   <li>{@code response} — final assistant response (carries response text)</li>
 *   <li>{@code clarification} — the query rewriter needs clarification before
 *       calling the model (carries the question; the SSE payload also includes the
 *       structured {@code question}/{@code reason}/{@code options})</li>
 *   <li>{@code limit} — the run stopped because of a hard Agent Loop limit
 *       (max-turns / max-tool-calls / token or cost budget). Carries structured
 *       {@code sessionId}/{@code type}/{@code limit}/{@code message}; followed by a
 *       normal {@code done} event (with {@code limitReached=true}) and normal emitter
 *       completion, preserving partial text and usage/cost.</li>
 *   <li>{@code approval_required} — DEFAULT mode stopped before executing a
 *       side-effecting tool and needs explicit user approval. Carries
 *       {@code approvalId}/{@code toolName}/{@code category}/{@code arguments}
 *       (sanitized/truncated)/{@code timeoutSeconds}/{@code message}/{@code sessionId}/
 *       {@code requestedAt}. Reply via {@code POST /api/chat/approvals/{approvalId}}.</li>
 *   <li>{@code approval_resolved} — the approval reached a terminal state
 *       (APPROVED / DENIED / TIMEOUT / CANCELLED); carries {@code approvalId},
 *       {@code toolName}, {@code status}.</li>
 *   <li>{@code error} — execution failed (carries error message)</li>
 *   <li>{@code done} — stream complete (carries usage stats)</li>
 * </ul>
 */
public record ChatStreamEvent(String type, String content) {

    public static ChatStreamEvent session(String sessionId) {
        return new ChatStreamEvent("session", sessionId);
    }

    public static ChatStreamEvent turn(int turn) {
        return new ChatStreamEvent("turn", String.valueOf(turn));
    }

    public static ChatStreamEvent tool(String toolName, String resultSummary) {
        return new ChatStreamEvent("tool", toolName + ": " + resultSummary);
    }

    public static ChatStreamEvent response(String text) {
        return new ChatStreamEvent("response", text);
    }

    public static ChatStreamEvent clarification(String question, String reason) {
        String content = reason == null || reason.isBlank() ? question : question + " (" + reason + ")";
        return new ChatStreamEvent("clarification", content);
    }

    public static ChatStreamEvent error(String message) {
        return new ChatStreamEvent("error", message);
    }

    public static ChatStreamEvent done(String usage) {
        return new ChatStreamEvent("done", usage);
    }
}
