package uct8086.ai.core.approval;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import uct8086.ai.common.approval.ApprovalRequest;
import uct8086.ai.common.approval.ApprovalResult;
import uct8086.ai.common.approval.ApprovalStatus;
import uct8086.ai.core.config.HarnessProperties;

/**
 * In-memory registry and lifecycle manager for interactive tool approvals.
 *
 * <p>Flow: the streaming agent creates a pending approval, emits the SSE
 * {@code approval_required} event and blocks in {@link #await}; the HTTP approval
 * endpoint calls {@link #decide} which CAS-transitions PENDING → APPROVED/DENIED and
 * wakes the waiter immediately. Timeout and run cancellation are terminal too
 * (timeout is treated as a denial). Every request is bounded by
 * {@code uct8086.ai.approval.max-pending} and cleaned up by the waiting handler's
 * {@code finally} block.
 */
@Service
public class ToolApprovalService {

    private static final Logger log = LoggerFactory.getLogger(ToolApprovalService.class);

    /** Outcome of a decision HTTP request. */
    public enum DecisionOutcome {
        RESOLVED,
        ALREADY_FINALIZED,
        NOT_FOUND,
        FORBIDDEN,
        INVALID
    }

    /** Result of applying a user decision to an approval. */
    public record DecideResult(DecisionOutcome outcome, ApprovalStatus status, String approvalId) {
    }

    private final Map<String, PendingApproval> pending = new ConcurrentHashMap<>();
    private final HarnessProperties properties;

    public ToolApprovalService(HarnessProperties properties) {
        this.properties = properties != null ? properties : new HarnessProperties();
    }

    /** Configured approval timeout in seconds (always >= 1). */
    public int timeoutSeconds() {
        int configured = properties.getApproval().getTimeoutSeconds();
        return configured > 0 ? configured : 60;
    }

    /** Configured concurrent pending-approval cap (always >= 1). */
    public int maxPending() {
        int configured = properties.getApproval().getMaxPending();
        return configured > 0 ? configured : 100;
    }

    /**
     * Register a new pending approval. Returns {@code null} (fail closed) when the
     * configured pending cap is reached.
     */
    public PendingApproval create(ApprovalRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Approval request must not be null");
        }
        pruneStale();
        if (pending.size() >= maxPending()) {
            log.warn("[TOOL-APPROVAL] rejected: too many pending approvals (max={})", maxPending());
            return null;
        }
        String approvalId = UUID.randomUUID().toString();
        PendingApproval approval = new PendingApproval(
                approvalId,
                request.userId(),
                request.sessionId(),
                request.runId(),
                request.toolName(),
                request.category(),
                request.arguments() == null ? Map.of() : request.arguments(),
                timeoutSeconds(),
                System.currentTimeMillis());
        pending.put(approvalId, approval);
        return approval;
    }

    /**
     * Block until the approval is decided, times out, or the run is cancelled. Returns
     * a terminal {@link ApprovalResult}; never {@link ApprovalStatus#PENDING}.
     */
    public ApprovalResult await(PendingApproval approval, BooleanSupplier cancelled) {
        if (approval == null) {
            return ApprovalResult.unavailable("审批请求无效，未执行工具");
        }
        long deadline = approval.createdAtMs() + Math.max(1, approval.timeoutSeconds()) * 1000L;
        while (true) {
            if (cancelled != null && cancelled.getAsBoolean()) {
                return cancelInternal(approval);
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                if (approval.transition(ApprovalStatus.TIMEOUT, false)) {
                    log.info("[TOOL-APPROVAL] timeout approvalId={} tool={} timeoutSeconds={}",
                            approval.approvalId(), approval.toolName(), approval.timeoutSeconds());
                    return resultFor(approval, ApprovalStatus.TIMEOUT);
                }
                ApprovalStatus status = approval.status();
                if (status != ApprovalStatus.PENDING) {
                    return resultFor(approval, status);
                }
                continue;
            }
            try {
                approval.future().get(Math.min(remaining, 100L), TimeUnit.MILLISECONDS);
                return resultFor(approval, approval.status());
            } catch (TimeoutException ignored) {
                // Re-check cancellation/deadline on the next iteration.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return cancelInternal(approval);
            } catch (ExecutionException e) {
                return cancelInternal(approval);
            }
        }
    }

    /**
     * Apply a user decision ({@code approve} / {@code deny}) with ownership and
     * one-shot semantics. Unknown ids → NOT_FOUND; other user's id → FORBIDDEN (state
     * untouched); already terminal → ALREADY_FINALIZED (idempotent no-op).
     */
    public DecideResult decide(String approvalId, Long userId, String decision) {
        String normalizedDecision = decision == null ? "" : decision.trim().toLowerCase(Locale.ROOT);
        boolean approve;
        if ("approve".equals(normalizedDecision) || "approved".equals(normalizedDecision)) {
            approve = true;
        } else if ("deny".equals(normalizedDecision) || "denied".equals(normalizedDecision)) {
            approve = false;
        } else {
            return new DecideResult(DecisionOutcome.INVALID, null, approvalId);
        }
        if (approvalId == null || approvalId.isBlank()) {
            return new DecideResult(DecisionOutcome.NOT_FOUND, null, approvalId);
        }
        String id = approvalId.trim();
        PendingApproval approval = pending.get(id);
        if (approval == null) {
            return new DecideResult(DecisionOutcome.NOT_FOUND, null, id);
        }
        if (userId == null || !userId.equals(approval.userId())) {
            log.warn("[TOOL-APPROVAL] forbidden decision attempt approvalId={} expectedUser={} actualUser={}",
                    approval.approvalId(), approval.userId(), userId);
            return new DecideResult(DecisionOutcome.FORBIDDEN, approval.status(), approval.approvalId());
        }
        ApprovalStatus target = approve ? ApprovalStatus.APPROVED : ApprovalStatus.DENIED;
        if (!approval.transition(target, approve)) {
            return new DecideResult(DecisionOutcome.ALREADY_FINALIZED, approval.status(), approval.approvalId());
        }
        log.info("[TOOL-APPROVAL] decision approvalId={} tool={} user={} session={} status={}",
                approval.approvalId(), approval.toolName(), approval.userId(),
                approval.sessionId(), target);
        return new DecideResult(DecisionOutcome.RESOLVED, target, approval.approvalId());
    }

    /** Cancel one pending approval (idempotent). */
    public ApprovalResult cancel(PendingApproval approval) {
        if (approval == null) {
            return ApprovalResult.unavailable("审批请求无效，未执行工具");
        }
        return cancelInternal(approval);
    }

    /** Cancel every pending approval belonging to one run (called on stop/cancel). */
    public int cancelByRun(String runId) {
        if (runId == null || runId.isBlank()) {
            return 0;
        }
        int cancelled = 0;
        for (PendingApproval approval : pending.values()) {
            if (runId.equals(approval.runId()) && approval.transition(ApprovalStatus.CANCELLED, false)) {
                log.info("[TOOL-APPROVAL] cancelled approvalId={} tool={} runId={}",
                        approval.approvalId(), approval.toolName(), runId);
                cancelled++;
            }
        }
        return cancelled;
    }

    /** Remove a terminal/cleaned-up approval from the registry (request finally cleanup). */
    public void remove(String approvalId) {
        if (approvalId != null) {
            pending.remove(approvalId);
        }
    }

    /** Number of entries still tracked (pending or awaiting cleanup). */
    public int pendingCount() {
        return pending.size();
    }

    /** Look up one tracked approval (tests/diagnostics). */
    public Optional<PendingApproval> find(String approvalId) {
        return approvalId == null ? Optional.empty() : Optional.ofNullable(pending.get(approvalId));
    }

    private ApprovalResult cancelInternal(PendingApproval approval) {
        if (approval.transition(ApprovalStatus.CANCELLED, false)) {
            log.info("[TOOL-APPROVAL] cancelled approvalId={} tool={} runId={}",
                    approval.approvalId(), approval.toolName(), approval.runId());
        }
        return resultFor(approval, approval.status());
    }

    private ApprovalResult resultFor(PendingApproval approval, ApprovalStatus status) {
        return switch (status) {
            case APPROVED -> ApprovalResult.approved(approval.approvalId());
            case DENIED -> ApprovalResult.denied(approval.approvalId(),
                    "用户拒绝执行工具 '" + approval.toolName() + "'");
            case TIMEOUT -> ApprovalResult.timeout(approval.approvalId(),
                    "审批超时（" + approval.timeoutSeconds() + " 秒），已拒绝执行工具 '"
                            + approval.toolName() + "'");
            case CANCELLED -> ApprovalResult.cancelled(approval.approvalId(),
                    "审批已取消，未执行工具 '" + approval.toolName() + "'");
            case PENDING -> ApprovalResult.unavailable(
                    "审批状态异常，未执行工具 '" + approval.toolName() + "'");
        };
    }

    /**
     * Best-effort cleanup for orphaned entries whose waiter died: anything older than
     * its timeout + 60s grace is cancelled and removed so memory stays bounded.
     */
    private void pruneStale() {
        long now = System.currentTimeMillis();
        for (PendingApproval approval : pending.values()) {
            long maxAgeMs = (Math.max(1, approval.timeoutSeconds()) + 60L) * 1000L;
            if (now - approval.createdAtMs() > maxAgeMs) {
                approval.transition(ApprovalStatus.CANCELLED, false);
                pending.remove(approval.approvalId(), approval);
                log.info("[TOOL-APPROVAL] pruned stale approvalId={} tool={}",
                        approval.approvalId(), approval.toolName());
            }
        }
    }
}
