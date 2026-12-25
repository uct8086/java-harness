package uct8086.ai.common.approval;

/**
 * Per-request callback used by the tool execution layer to request user approval for
 * a side-effecting tool. Implementations decide how (streaming SSE + await, or the
 * synchronous fail-closed policy) without the execution layer knowing the transport.
 */
@FunctionalInterface
public interface ToolApprovalHandler {

    /**
     * Request approval for one tool execution and return the final decision (never
     * {@link ApprovalStatus#PENDING}). Implementations must not throw: any internal
     * failure must fail closed with a denial result.
     */
    ApprovalResult requestApproval(ApprovalRequest request);

    /** A handler that denies every request with the given message (fail closed). */
    static ToolApprovalHandler denyingAll(String message) {
        return request -> ApprovalResult.unavailable(message);
    }
}
