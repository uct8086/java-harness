package uct8086.ai.core.approval;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uct8086.ai.common.approval.ApprovalRequest;
import uct8086.ai.common.approval.ApprovalResult;
import uct8086.ai.common.approval.ApprovalStatus;
import uct8086.ai.core.config.HarnessProperties;

import static org.assertj.core.api.Assertions.assertThat;

class ToolApprovalServiceTest {

    private HarnessProperties properties;
    private ToolApprovalService service;
    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        service = new ToolApprovalService(properties);
        executor = Executors.newSingleThreadExecutor();
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    private static ApprovalRequest request(long userId, String toolName, String runId) {
        return new ApprovalRequest(userId, "s1", runId, toolName, "SHELL",
                Map.of("command", "echo hi"), "requires approval");
    }

    @Test
    void approveResolvesPendingAndAwaitReturnsApproved() {
        PendingApproval pending = service.create(request(7L, "bash", "run-1"));
        assertThat(pending).isNotNull();
        assertThat(service.pendingCount()).isEqualTo(1);

        ToolApprovalService.DecideResult result = service.decide(pending.approvalId(), 7L, "approve");

        assertThat(result.outcome()).isEqualTo(ToolApprovalService.DecisionOutcome.RESOLVED);
        assertThat(result.status()).isEqualTo(ApprovalStatus.APPROVED);
        ApprovalResult awaited = service.await(pending, () -> false);
        assertThat(awaited.approved()).isTrue();
        assertThat(awaited.status()).isEqualTo(ApprovalStatus.APPROVED);

        service.remove(pending.approvalId());
        assertThat(service.pendingCount()).isZero();
    }

    @Test
    void denyResolvesPendingAsDeniedWithUserMessage() {
        PendingApproval pending = service.create(request(7L, "write_file", "run-1"));

        ToolApprovalService.DecideResult result = service.decide(pending.approvalId(), 7L, "deny");

        assertThat(result.outcome()).isEqualTo(ToolApprovalService.DecisionOutcome.RESOLVED);
        assertThat(result.status()).isEqualTo(ApprovalStatus.DENIED);
        ApprovalResult awaited = service.await(pending, () -> false);
        assertThat(awaited.approved()).isFalse();
        assertThat(awaited.status()).isEqualTo(ApprovalStatus.DENIED);
        assertThat(awaited.message()).contains("用户拒绝执行工具 'write_file'");
    }

    @Test
    void awaitTimesOutAndTreatsAsDenial() {
        properties.getApproval().setTimeoutSeconds(1);
        PendingApproval pending = service.create(request(7L, "bash", "run-timeout"));
        long start = System.currentTimeMillis();

        ApprovalResult result = service.await(pending, () -> false);

        long elapsed = System.currentTimeMillis() - start;
        assertThat(result.status()).isEqualTo(ApprovalStatus.TIMEOUT);
        assertThat(result.approved()).isFalse();
        assertThat(result.message()).contains("审批超时").contains("bash");
        assertThat(elapsed).isBetween(800L, 4000L);
        assertThat(pending.status()).isEqualTo(ApprovalStatus.TIMEOUT);
        assertThat(service.pendingCount()).isEqualTo(1);
    }

    @Test
    void cancelledSupplierCancelsImmediately() {
        PendingApproval pending = service.create(request(7L, "bash", "run-cancel"));

        ApprovalResult result = service.await(pending, () -> true);

        assertThat(result.status()).isEqualTo(ApprovalStatus.CANCELLED);
        assertThat(result.approved()).isFalse();
        assertThat(result.message()).contains("审批已取消").contains("bash");
    }

    @Test
    void cancelByRunWakesWaitingThread() throws Exception {
        PendingApproval pending = service.create(request(7L, "bash", "run-stop"));
        Future<ApprovalResult> future = executor.submit(() -> service.await(pending, () -> false));
        Thread.sleep(150);
        assertThat(pending.status()).isEqualTo(ApprovalStatus.PENDING);

        int cancelled = service.cancelByRun("run-stop");
        ApprovalResult result = future.get(2, TimeUnit.SECONDS);

        assertThat(cancelled).isEqualTo(1);
        assertThat(result.status()).isEqualTo(ApprovalStatus.CANCELLED);
        assertThat(service.cancelByRun("run-other")).isZero();
    }

    @Test
    void decideIsOwnershipCheckedOneShotAndReportsUnknownOrInvalid() {
        PendingApproval pending = service.create(request(7L, "bash", "run-1"));
        String id = pending.approvalId();

        assertThat(service.decide("unknown-id", 7L, "approve").outcome())
                .isEqualTo(ToolApprovalService.DecisionOutcome.NOT_FOUND);
        assertThat(service.decide(id, 7L, "maybe").outcome())
                .isEqualTo(ToolApprovalService.DecisionOutcome.INVALID);
        ToolApprovalService.DecideResult crossUser = service.decide(id, 8L, "approve");
        assertThat(crossUser.outcome()).isEqualTo(ToolApprovalService.DecisionOutcome.FORBIDDEN);
        assertThat(pending.status()).isEqualTo(ApprovalStatus.PENDING);

        assertThat(service.decide(id, 7L, "deny").outcome())
                .isEqualTo(ToolApprovalService.DecisionOutcome.RESOLVED);
        ToolApprovalService.DecideResult duplicate = service.decide(id, 7L, "approve");
        assertThat(duplicate.outcome()).isEqualTo(ToolApprovalService.DecisionOutcome.ALREADY_FINALIZED);
        assertThat(duplicate.status()).isEqualTo(ApprovalStatus.DENIED);
    }

    @Test
    void createIsBoundedByMaxPendingAndCleanupFreesSlot() {
        properties.getApproval().setMaxPending(1);
        PendingApproval first = service.create(request(7L, "bash", "run-1"));
        PendingApproval second = service.create(request(8L, "bash", "run-2"));

        assertThat(first).isNotNull();
        assertThat(second).isNull();
        assertThat(service.pendingCount()).isEqualTo(1);

        service.cancel(first);
        service.remove(first.approvalId());
        PendingApproval third = service.create(request(9L, "bash", "run-3"));
        assertThat(third).isNotNull();
    }

    @Test
    void timeoutIsRoundedUpToMinimumOneSecond() {
        properties.getApproval().setTimeoutSeconds(0);
        assertThat(service.timeoutSeconds()).isEqualTo(60);
        properties.getApproval().setTimeoutSeconds(-5);
        assertThat(service.timeoutSeconds()).isEqualTo(60);
        properties.getApproval().setTimeoutSeconds(12);
        assertThat(service.timeoutSeconds()).isEqualTo(12);
    }
}
