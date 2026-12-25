package uct8086.ai.core.tool;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.enums.ToolInvocationStatus;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.config.HarnessProperties;

/**
 * Verifies stale RUNNING tool-invocation journal recovery: rows older than
 * stale-seconds become FAILED/INTERNAL with finished_at/duration_ms, fresh/terminal rows
 * are untouched, audit rows are never deleted, DB failures are swallowed, and the
 * idempotency semantics stay intact (same key rejected, new runId/ key allowed).
 */
class ToolInvocationJournalCleanupTest {

    private static ToolExecutionContext context(String runId) {
        return new ToolExecutionContext("s1", Path.of("."), PermissionMode.AUTO, 7L, null,
                runId, null, () -> false);
    }

    private static HarnessProperties props() {
        HarnessProperties props = new HarnessProperties();
        props.getToolInvocation().setStaleSeconds(1800);
        props.getToolInvocation().setCleanupBatchSize(100);
        return props;
    }

    @Test
    void staleRunningRowsAreRecoveredAsFailedWithoutDeletingAuditRows() {
        HarnessProperties props = props();
        ToolJournalTestSupport.FakeMapper fake = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService journal = new ToolInvocationJournalService(fake.mapper(), props);
        Map<String, Object> args = Map.of("path", "a.txt", "content", "x");

        ToolInvocationJournalService.ClaimResult stale =
                journal.claimSideEffect("write_file", ToolCategory.FILE_IO, args,
                        context("run-stale"));
        ToolInvocationJournalService.ClaimResult fresh =
                journal.claimSideEffect("write_file", ToolCategory.FILE_IO,
                        Map.of("path", "b.txt"), context("run-fresh"));
        ToolInvocationJournalService.ClaimResult completed =
                journal.claimSideEffect("write_file", ToolCategory.FILE_IO,
                        Map.of("path", "c.txt"), context("run-done"));
        journal.complete("write_file", ToolCategory.FILE_IO, Map.of("path", "c.txt"),
                context("run-done"), completed, true, ToolResult.success("ok"), 1, false,
                System.currentTimeMillis());

        List<ToolInvocationEntity> rows = fake.rows();
        assertThat(rows).hasSize(3);
        ToolInvocationEntity staleRow = rows.stream()
                .filter(r -> r.getRunId().equals("run-stale")).findFirst().orElseThrow();
        ToolInvocationEntity freshRow = rows.stream()
                .filter(r -> r.getRunId().equals("run-fresh")).findFirst().orElseThrow();
        ToolInvocationEntity completedRow = rows.stream()
                .filter(r -> r.getRunId().equals("run-done")).findFirst().orElseThrow();
        staleRow.setStartedAt(LocalDateTime.now().minusSeconds(3600));
        completedRow.setStartedAt(LocalDateTime.now().minusSeconds(7200));
        freshRow.setStartedAt(LocalDateTime.now().minusSeconds(60));

        int recovered = journal.cleanupStaleInvocations();

        assertThat(recovered).isEqualTo(1);
        assertThat(fake.rows()).hasSize(3);
        assertThat(staleRow.getStatus()).isEqualTo(ToolInvocationStatus.FAILED.name());
        assertThat(staleRow.getErrorType()).isEqualTo(ToolErrorType.INTERNAL.name());
        assertThat(staleRow.getResultText()).isEqualTo(ToolInvocationJournalService.STALE_RESULT_TEXT);
        assertThat(staleRow.getFinishedAt()).isNotNull();
        assertThat(staleRow.getDurationMs()).isGreaterThanOrEqualTo(3_500_000L);
        assertThat(freshRow.getStatus()).isEqualTo(ToolInvocationStatus.RUNNING.name());
        assertThat(freshRow.getFinishedAt()).isNull();
        assertThat(completedRow.getStatus()).isEqualTo(ToolInvocationStatus.SUCCEEDED.name());

        // Idempotency: the stale key is now FAILED, so the same write call is rejected
        // (no auto retry); a new runId gets a new key and proceeds.
        ToolInvocationJournalService.ClaimResult retrySame =
                journal.claimSideEffect("write_file", ToolCategory.FILE_IO, args,
                        context("run-stale"));
        assertThat(retrySame.outcome())
                .isEqualTo(ToolInvocationJournalService.ClaimOutcome.PREVIOUS_FAILED);
        ToolInvocationJournalService.ClaimResult newRequest =
                journal.claimSideEffect("write_file", ToolCategory.FILE_IO, args,
                        context("run-new"));
        assertThat(newRequest.outcome())
                .isEqualTo(ToolInvocationJournalService.ClaimOutcome.PROCEED);

        // Idempotent second cleanup recovers nothing more of the original stale row.
        staleRow.setStatus(ToolInvocationStatus.FAILED.name());
        staleRow.setStartedAt(LocalDateTime.now().minusSeconds(3600));
        assertThat(journal.cleanupStaleInvocations()).isZero();
    }

    @Test
    void databaseFailureIsLoggedAndNeverThrows() {
        HarnessProperties props = props();
        ToolJournalTestSupport.FakeMapper fake = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService journal = new ToolInvocationJournalService(fake.mapper(), props);
        journal.claimSideEffect("write_file", ToolCategory.FILE_IO, Map.of("path", "a"),
                context("run-1"));
        fake.rows().get(0).setStartedAt(LocalDateTime.now().minusSeconds(3600));
        fake.failLookups = true;
        assertThat(journal.cleanupStaleInvocations()).isZero();
        assertThat(fake.rows().get(0).getStatus()).isEqualTo("RUNNING");

        fake.failLookups = false;
        fake.failInserts = true;
        assertThat(journal.cleanupStaleInvocations()).isZero();
        assertThat(fake.rows().get(0).getStatus()).isEqualTo("RUNNING");

        // Startup and scheduled entry points also never throw.
        journal.scheduledCleanupStale();
        journal.cleanupStaleOnStartup();
    }

    @Test
    void cleanupIsSkippedWhenJournalDisabledOrStartupDisabled() {
        HarnessProperties props = props();
        ToolJournalTestSupport.FakeMapper fake = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService journal = new ToolInvocationJournalService(fake.mapper(), props);
        journal.claimSideEffect("write_file", ToolCategory.FILE_IO, Map.of("path", "a"),
                context("run-1"));
        fake.rows().get(0).setStartedAt(LocalDateTime.now().minusSeconds(3600));
        props.setToolInvocationJournalEnabled(false);
        assertThat(journal.cleanupStaleInvocations()).isZero();
        assertThat(fake.rows().get(0).getStatus()).isEqualTo("RUNNING");

        props.setToolInvocationJournalEnabled(true);
        props.getToolInvocation().setCleanupOnStartup(false);
        journal.cleanupStaleOnStartup();
        assertThat(fake.rows().get(0).getStatus()).isEqualTo("RUNNING");
        assertThat(journal.cleanupStaleInvocations()).isEqualTo(1);
        assertThat(fake.rows().get(0).getStatus()).isEqualTo("FAILED");
    }
}
