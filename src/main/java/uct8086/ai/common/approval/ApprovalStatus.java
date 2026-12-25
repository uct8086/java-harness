package uct8086.ai.common.approval;

/**
 * Lifecycle status of one tool approval request.
 */
public enum ApprovalStatus {
    /** Waiting for the user decision. */
    PENDING,
    /** The user approved tool execution. */
    APPROVED,
    /** The user explicitly denied tool execution. */
    DENIED,
    /** No decision arrived before the configured timeout (treated as denied). */
    TIMEOUT,
    /** The run was cancelled/stopped/disconnected while waiting. */
    CANCELLED
}
