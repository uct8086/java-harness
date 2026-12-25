package uct8086.ai.common.approval;

import java.util.Map;

/**
 * One tool-approval request raised when a tool with external side effects is about
 * to execute in DEFAULT permission mode.
 *
 * <p>{@code arguments} must already be sanitized via
 * {@link ApprovalArgumentsSanitizer#sanitize(Map)}; raw arguments are never passed
 * into approval events/traces/logs.
 */
public record ApprovalRequest(
        Long userId,
        String sessionId,
        String runId,
        String toolName,
        String category,
        Map<String, Object> arguments,
        String reason
) {
    public ApprovalRequest withRunId(String newRunId) {
        return new ApprovalRequest(userId, sessionId, newRunId, toolName, category, arguments, reason);
    }
}
