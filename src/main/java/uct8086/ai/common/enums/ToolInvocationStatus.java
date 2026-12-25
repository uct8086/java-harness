package uct8086.ai.common.enums;

/**
 * Persisted lifecycle status of one logical tool invocation in
 * {@code harness_tool_invocation}.
 */
public enum ToolInvocationStatus {
    /** Side-effecting invocation claimed and currently executing. */
    RUNNING,
    /** Completed without an error. */
    SUCCEEDED,
    /** Executed but returned an error / threw an exception. */
    FAILED,
    /** Rejected by permission/approval policy before execution. */
    DENIED,
    /** Rejected before execution by schema/business validation. */
    REJECTED,
    /** Aborted because the run/tool was cancelled. */
    CANCELLED
}
