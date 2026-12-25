package uct8086.ai.core.approval;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import uct8086.ai.common.approval.ApprovalStatus;

/**
 * In-memory handle for one pending tool-approval request. The first terminal
 * transition (decision or timeout/cancel) wins via CAS; the decision future wakes the
 * waiting tool thread immediately.
 */
public final class PendingApproval {

    private final String approvalId;
    private final Long userId;
    private final String sessionId;
    private final String runId;
    private final String toolName;
    private final String category;
    private final Map<String, Object> arguments;
    private final int timeoutSeconds;
    private final long createdAtMs;
    private final AtomicReference<ApprovalStatus> status =
            new AtomicReference<>(ApprovalStatus.PENDING);
    private final CompletableFuture<Boolean> future = new CompletableFuture<>();

    PendingApproval(String approvalId, Long userId, String sessionId, String runId,
                    String toolName, String category, Map<String, Object> arguments,
                    int timeoutSeconds, long createdAtMs) {
        this.approvalId = approvalId;
        this.userId = userId;
        this.sessionId = sessionId;
        this.runId = runId;
        this.toolName = toolName;
        this.category = category;
        this.arguments = arguments;
        this.timeoutSeconds = timeoutSeconds;
        this.createdAtMs = createdAtMs;
    }

    public String approvalId() {
        return approvalId;
    }

    public Long userId() {
        return userId;
    }

    public String sessionId() {
        return sessionId;
    }

    public String runId() {
        return runId;
    }

    public String toolName() {
        return toolName;
    }

    public String category() {
        return category;
    }

    public Map<String, Object> arguments() {
        return arguments;
    }

    public int timeoutSeconds() {
        return timeoutSeconds;
    }

    public long createdAtMs() {
        return createdAtMs;
    }

    public ApprovalStatus status() {
        return status.get();
    }

    CompletableFuture<Boolean> future() {
        return future;
    }

    /** Atomically transition from PENDING to a terminal status; false if already terminal. */
    boolean transition(ApprovalStatus target, boolean approved) {
        if (status.compareAndSet(ApprovalStatus.PENDING, target)) {
            future.complete(approved);
            return true;
        }
        return false;
    }
}
