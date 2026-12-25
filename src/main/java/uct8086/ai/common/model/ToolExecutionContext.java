package uct8086.ai.common.model;

import uct8086.ai.common.approval.ToolApprovalHandler;
import uct8086.ai.common.enums.PermissionMode;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;

/**
 * Context passed to tools during execution.
 * Contains session info, working directory, permissions and the per-run tool
 * approval channel (DEFAULT-mode write tools require explicit user approval), plus
 * the per-run idempotency/cancellation identity used by the tool execution pipeline.
 *
 * <p>{@code runId}/{@code toolCallId}/{@code cancelled} were added in P0 batch 2B;
 * the legacy 3-arg and 5-arg constructors remain source-compatible and default to
 * {@code null}/{@code null}/{@code () -> false}.
 *
 * <p>P1 phase A adds {@code agentDepth}/{@code agentName} so sub-agent tools can
 * enforce the recursion depth limit ({@code max-subagent-depth}; main agent = 0,
 * directly spawned sub-agent = 1) and report the current agent name. The legacy
 * 8-arg constructor defaults to depth 0 / name null.
 */
public record ToolExecutionContext(
        String sessionId,
        Path workingDirectory,
        PermissionMode permissionMode,
        Long userId,
        ToolApprovalHandler approvalHandler,
        String runId,
        String toolCallId,
        BooleanSupplier cancelled,
        int agentDepth,
        String agentName
) {
    /** Backward-compatible constructor without agent depth/name. */
    public ToolExecutionContext(String sessionId, Path workingDirectory, PermissionMode permissionMode,
                                Long userId, ToolApprovalHandler approvalHandler,
                                String runId, String toolCallId, BooleanSupplier cancelled) {
        this(sessionId, workingDirectory, permissionMode, userId, approvalHandler, runId,
                toolCallId, cancelled, 0, null);
    }

    /** Backward-compatible constructor without user/approval channel (fail-closed). */
    public ToolExecutionContext(String sessionId, Path workingDirectory, PermissionMode permissionMode) {
        this(sessionId, workingDirectory, permissionMode, null, null, null, null, () -> false);
    }

    /** Backward-compatible constructor without run/cancellation identity. */
    public ToolExecutionContext(String sessionId, Path workingDirectory, PermissionMode permissionMode,
                                Long userId, ToolApprovalHandler approvalHandler) {
        this(sessionId, workingDirectory, permissionMode, userId, approvalHandler,
                null, null, () -> false);
    }

    public ToolExecutionContext(String sessionId, Path workingDirectory, PermissionMode permissionMode,
                                Long userId, ToolApprovalHandler approvalHandler,
                                String runId, String toolCallId, BooleanSupplier cancelled,
                                int agentDepth, String agentName) {
        this.sessionId = sessionId;
        this.workingDirectory = workingDirectory;
        this.permissionMode = permissionMode;
        this.userId = userId;
        this.approvalHandler = approvalHandler;
        this.runId = runId;
        this.toolCallId = toolCallId;
        this.cancelled = cancelled != null ? cancelled : () -> false;
        this.agentDepth = Math.max(0, agentDepth);
        this.agentName = agentName;
    }

    public ToolExecutionContext withApprovalHandler(ToolApprovalHandler handler) {
        return new ToolExecutionContext(sessionId, workingDirectory, permissionMode, userId, handler,
                runId, toolCallId, cancelled, agentDepth, agentName);
    }

    public ToolExecutionContext withToolCallId(String newToolCallId) {
        return new ToolExecutionContext(sessionId, workingDirectory, permissionMode, userId,
                approvalHandler, runId, newToolCallId, cancelled, agentDepth, agentName);
    }

    public ToolExecutionContext withRunIdAndCancel(String newRunId, BooleanSupplier newCancelled) {
        return new ToolExecutionContext(sessionId, workingDirectory, permissionMode, userId,
                approvalHandler, newRunId, toolCallId, newCancelled, agentDepth, agentName);
    }

    public ToolExecutionContext withCancelled(BooleanSupplier newCancelled) {
        return new ToolExecutionContext(sessionId, workingDirectory, permissionMode, userId,
                approvalHandler, runId, toolCallId, newCancelled, agentDepth, agentName);
    }

    /** True when the run's cancel flag is set or the executing thread was interrupted. */
    public boolean isCancelled() {
        if (Thread.currentThread().isInterrupted()) {
            return true;
        }
        try {
            return cancelled != null && cancelled.getAsBoolean();
        } catch (Exception e) {
            return true;
        }
    }
}
