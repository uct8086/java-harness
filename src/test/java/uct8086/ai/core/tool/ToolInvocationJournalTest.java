package uct8086.ai.core.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.enums.ToolInvocationStatus;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.hook.HookManager;
import uct8086.ai.core.permission.DefaultPermissionChecker;
import uct8086.ai.metrics.ChatMetrics;
import uct8086.ai.observability.TraceRecorder;

/**
 * Verifies tool idempotency keys, journal persistence/redaction, side-effect replay and
 * concurrency protection, failed-write blocking, read-only audit, and DB best-effort.
 */
class ToolInvocationJournalTest {

    private static ToolExecutionContext context(String runId) {
        return new ToolExecutionContext("s1", Path.of("."), PermissionMode.AUTO, 7L, null,
                runId, null, () -> false);
    }

    private static DefaultToolExecutionService service(ToolRegistry registry,
                                                        HarnessProperties props,
                                                        ToolInvocationJournalService journal,
                                                        ToolRetryPolicy policy) {
        return new DefaultToolExecutionService(registry,
                new DefaultPermissionChecker(props), new HookManager(), props, journal,
                new ToolSchemaValidator(), policy != null ? policy : ToolRetryPolicy.from(props));
    }

    // -------------------------------------------------------------- key design

    @Test
    void idempotencyKeyAndArgumentsHashAreDeterministicAndScoped() {
        Map<String, Object> args1 = new LinkedHashMap<>();
        args1.put("path", "a.txt");
        args1.put("content", "hello");
        Map<String, Object> args2 = new LinkedHashMap<>();
        args2.put("content", "hello");
        args2.put("path", "a.txt");

        String hash1 = ToolIdempotencyKeyGenerator.argumentsHash(args1);
        String hash2 = ToolIdempotencyKeyGenerator.argumentsHash(args2);
        assertThat(hash1).isEqualTo(hash2).hasSize(64).matches("[0-9a-f]+");
        assertThat(ToolIdempotencyKeyGenerator.argumentsHash(Map.of("path", "a.txt", "content", "other")))
                .isNotEqualTo(hash1);

        String key1 = ToolIdempotencyKeyGenerator.idempotencyKey(
                7L, "run-1", "s1", null, "write_file", args1, true);
        String key2 = ToolIdempotencyKeyGenerator.idempotencyKey(
                7L, "run-1", "s1", null, "write_file", args2, true);
        assertThat(key1).isEqualTo(key2).startsWith("idem:").hasSize(69);
        assertThat(ToolIdempotencyKeyGenerator.idempotencyKey(
                8L, "run-1", "s1", null, "write_file", args1, true)).isNotEqualTo(key1);
        assertThat(ToolIdempotencyKeyGenerator.idempotencyKey(
                7L, "run-2", "s1", null, "write_file", args1, true)).isNotEqualTo(key1);
        assertThat(ToolIdempotencyKeyGenerator.idempotencyKey(
                7L, "run-1", "s1", "call-9", "write_file", args1, true)).isNotEqualTo(key1);

        String audit1 = ToolIdempotencyKeyGenerator.idempotencyKey(
                7L, "run-1", "s1", null, "read_file", args1, false);
        String audit2 = ToolIdempotencyKeyGenerator.idempotencyKey(
                7L, "run-1", "s1", null, "read_file", args1, false);
        assertThat(audit1).startsWith("audit:").hasSize(70).isNotEqualTo(audit2);
        assertThat(ToolIdempotencyKeyGenerator.idempotencyKey(
                7L, "run-1", "s1", "call-1", "read_file", args1, false))
                .isEqualTo(ToolIdempotencyKeyGenerator.idempotencyKey(
                        7L, "run-1", "s1", "call-1", "read_file", args1, false));
    }

    // -------------------------------------------------------- journal lifecycle

    @Test
    void journalSanitizesTruncatesAndPersistsFullMetadata() {
        HarnessProperties props = new HarnessProperties();
        props.setToolJournalMaxChars(220);
        ToolJournalTestSupport.FakeMapper fake = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService journal = new ToolInvocationJournalService(fake.mapper(), props);
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("path", "a.txt");
        args.put("password", "supersecret-password");
        args.put("command", "curl -H \"Authorization: Bearer topsecret-token\" https://x");
        args.put("env", "export DB_PASSWORD=hunter2 API_TOKEN=leaked-token");
        args.put("content", "x".repeat(500));
        ToolExecutionContext ctx = context("run-1");

        ToolInvocationJournalService.ClaimResult claim =
                journal.claimSideEffect("write_file", ToolCategory.FILE_IO, args, ctx);
        assertThat(claim.proceed()).isTrue();
        assertThat(claim.journaled()).isTrue();
        assertThat(claim.recordId()).isNotNull();

        journal.complete("write_file", ToolCategory.FILE_IO, args, ctx, claim, true,
                ToolResult.success("ok token=abc123secret " + "y".repeat(400)),
                1, false, System.currentTimeMillis() - 5);

        List<ToolInvocationEntity> rows = fake.rows();
        assertThat(rows).hasSize(1);
        ToolInvocationEntity row = rows.get(0);
        assertThat(row.getToolName()).isEqualTo("write_file");
        assertThat(row.getCategory()).isEqualTo("FILE_IO");
        assertThat(row.getUserId()).isEqualTo(7L);
        assertThat(row.getSessionId()).isEqualTo("s1");
        assertThat(row.getRunId()).isEqualTo("run-1");
        assertThat(row.getStatus()).isEqualTo(ToolInvocationStatus.SUCCEEDED.name());
        assertThat(row.getErrorType()).isNull();
        assertThat(row.getAttempts()).isEqualTo(1);
        assertThat(row.getIdempotencyKey()).startsWith("idem:");
        assertThat(row.getArgumentsHash()).hasSize(64).matches("[0-9a-f]+");
        assertThat(row.getStartedAt()).isNotNull();
        assertThat(row.getFinishedAt()).isNotNull();
        assertThat(row.getDurationMs()).isNotNull().isGreaterThanOrEqualTo(0L);
        assertThat(row.getArgumentsJson())
                .doesNotContain("supersecret-password")
                .doesNotContain("topsecret-token")
                .doesNotContain("hunter2")
                .doesNotContain("leaked-token")
                .contains("***");
        assertThat(row.getArgumentsJson().length()).isLessThanOrEqualTo(220);
        assertThat(row.getResultText())
                .doesNotContain("abc123secret")
                .contains("[SECRET]");
        assertThat(row.getResultText().length()).isLessThanOrEqualTo(220);
    }

    @Test
    void claimHandlesRunningReplayFailedAndLookupFailure() {
        HarnessProperties props = new HarnessProperties();
        ToolJournalTestSupport.FakeMapper fake = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService journal = new ToolInvocationJournalService(fake.mapper(), props);
        Map<String, Object> args = Map.of("path", "a.txt", "content", "x");
        ToolExecutionContext ctx = context("run-1");

        ToolInvocationJournalService.ClaimResult first =
                journal.claimSideEffect("write_file", ToolCategory.FILE_IO, args, ctx);
        assertThat(first.outcome()).isEqualTo(ToolInvocationJournalService.ClaimOutcome.PROCEED);
        assertThat(fake.rows()).hasSize(1);
        assertThat(fake.rows().get(0).getStatus()).isEqualTo("RUNNING");

        ToolInvocationJournalService.ClaimResult running =
                journal.claimSideEffect("write_file", ToolCategory.FILE_IO, args, ctx);
        assertThat(running.outcome()).isEqualTo(ToolInvocationJournalService.ClaimOutcome.IN_PROGRESS);
        assertThat(running.rejectionResult().isError()).isTrue();
        assertThat(running.rejectionResult().errorType()).isEqualTo(ToolErrorType.BUSINESS);
        assertThat(running.rejectionResult().output()).contains("正在执行中");

        journal.complete("write_file", ToolCategory.FILE_IO, args, ctx, first, true,
                ToolResult.success("written"), 1, false, first.startedAtMs());
        ToolInvocationJournalService.ClaimResult replay =
                journal.claimSideEffect("write_file", ToolCategory.FILE_IO, args, ctx);
        assertThat(replay.outcome())
                .isEqualTo(ToolInvocationJournalService.ClaimOutcome.REPLAY_SUCCEEDED);
        assertThat(replay.cachedResult().output()).isEqualTo("written");
        assertThat(replay.cachedResult().isError()).isFalse();
        assertThat(replay.cachedResult().metadata()).containsEntry("idempotencyReplay", true);

        // Failed write cannot be auto-retried by the same idempotency key.
        ToolJournalTestSupport.FakeMapper fakeFailed = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService failedJournal =
                new ToolInvocationJournalService(fakeFailed.mapper(), props);
        ToolInvocationJournalService.ClaimResult failedClaim =
                failedJournal.claimSideEffect("bash", ToolCategory.SHELL, args, ctx);
        failedJournal.complete("bash", ToolCategory.SHELL, args, ctx, failedClaim, true,
                ToolResult.error("boom", ToolErrorType.INTERNAL), 1, false, failedClaim.startedAtMs());
        assertThat(fakeFailed.rows().get(0).getStatus()).isEqualTo("FAILED");
        assertThat(fakeFailed.rows().get(0).getErrorType()).isEqualTo("INTERNAL");
        ToolInvocationJournalService.ClaimResult previous =
                failedJournal.claimSideEffect("bash", ToolCategory.SHELL, args, ctx);
        assertThat(previous.outcome())
                .isEqualTo(ToolInvocationJournalService.ClaimOutcome.PREVIOUS_FAILED);
        assertThat(previous.rejectionResult().isError()).isTrue();
        assertThat(previous.rejectionResult().output()).contains("此前未成功");

        // Duplicate claim whose lookup fails must fail closed.
        ToolJournalTestSupport.FakeMapper fakeLookup = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService lookupJournal =
                new ToolInvocationJournalService(fakeLookup.mapper(), props);
        lookupJournal.claimSideEffect("bash", ToolCategory.SHELL, args, ctx);
        fakeLookup.failLookups = true;
        ToolInvocationJournalService.ClaimResult blocked =
                lookupJournal.claimSideEffect("bash", ToolCategory.SHELL, args, ctx);
        assertThat(blocked.outcome()).isEqualTo(ToolInvocationJournalService.ClaimOutcome.BLOCKED);
        assertThat(blocked.rejectionResult().output()).contains("幂等状态查询失败");
    }

    // ------------------------------------------------------- service integration

    @Test
    void sideEffectReplayReturnsCachedResultAndExecutesOnce() {
        HarnessProperties props = new HarnessProperties();
        ToolJournalTestSupport.FakeMapper fake = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService journal = new ToolInvocationJournalService(fake.mapper(), props);
        ToolRegistry registry = new ToolRegistry();
        ProbeTool write = new ProbeTool("write_file", false, false, List.of(ToolResult.success("written")));
        registry.register(write);
        DefaultToolExecutionService service = service(registry, props, journal, null);

        ToolResult first = service.execute("write_file", Map.of("path", "a.txt"), context("run-1"));
        ToolResult second = service.execute("write_file", Map.of("path", "a.txt"), context("run-1"));

        assertThat(first.isError()).isFalse();
        assertThat(first.output()).isEqualTo("written");
        assertThat(second.isError()).isFalse();
        assertThat(second.output()).isEqualTo("written");
        assertThat(second.metadata()).containsEntry("idempotencyReplay", true);
        assertThat(write.calls.get()).isEqualTo(1);
        assertThat(fake.rows()).hasSize(1);
        assertThat(fake.rows().get(0).getStatus()).isEqualTo("SUCCEEDED");
        assertThat(fake.rows().get(0).getAttempts()).isEqualTo(1);
    }

    @Test
    void failedWriteIsRecordedFailedAndNotAutoRetried() {
        HarnessProperties props = new HarnessProperties();
        ToolJournalTestSupport.FakeMapper fake = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService journal = new ToolInvocationJournalService(fake.mapper(), props);
        ToolRegistry registry = new ToolRegistry();
        ProbeTool write = new ProbeTool("bash", false, false,
                List.of(ToolResult.error("connection reset", ToolErrorType.TRANSIENT)));
        registry.register(write);
        DefaultToolExecutionService service = service(registry, props, journal, null);

        ToolResult first = service.execute("bash", Map.of("command", "echo hi"), context("run-1"));
        ToolResult second = service.execute("bash", Map.of("command", "echo hi"), context("run-1"));

        assertThat(first.isError()).isTrue();
        assertThat(first.errorType()).isEqualTo(ToolErrorType.TRANSIENT);
        assertThat(write.calls.get()).isEqualTo(1);
        assertThat(fake.rows().get(0).getStatus()).isEqualTo("FAILED");
        assertThat(fake.rows().get(0).getErrorType()).isEqualTo("TRANSIENT");
        assertThat(fake.rows().get(0).getAttempts()).isEqualTo(1);
        assertThat(second.isError()).isTrue();
        assertThat(second.errorType()).isEqualTo(ToolErrorType.BUSINESS);
        assertThat(second.output()).contains("此前未成功");
        assertThat(write.calls.get()).isEqualTo(1);
    }

    @Test
    void deniedApprovalAndSchemaRejectionAreJournaled() {
        HarnessProperties props = new HarnessProperties();
        ToolJournalTestSupport.FakeMapper fake = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService journal = new ToolInvocationJournalService(fake.mapper(), props);
        ToolRegistry registry = new ToolRegistry();
        ProbeTool write = new ProbeTool("write_file", false, true,
                List.of(ToolResult.success("should-not-run")));
        registry.register(write);
        DefaultToolExecutionService service = service(registry, props, journal, null);
        ToolExecutionContext deniedCtx = new ToolExecutionContext("s1", Path.of("."),
                PermissionMode.DEFAULT, 7L,
                request -> uct8086.ai.common.approval.ApprovalResult.denied("a1", "用户拒绝执行工具"),
                "run-1", null, () -> false);

        ToolResult denied = service.execute("write_file", Map.of("path", "a.txt"), deniedCtx);
        assertThat(denied.isError()).isTrue();
        assertThat(denied.errorType()).isEqualTo(ToolErrorType.PERMISSION_DENIED);
        assertThat(write.calls.get()).isZero();
        assertThat(fake.rows()).hasSize(1);
        ToolInvocationEntity deniedRow = fake.rows().get(0);
        assertThat(deniedRow.getStatus()).isEqualTo("DENIED");
        assertThat(deniedRow.getErrorType()).isEqualTo("PERMISSION_DENIED");
        assertThat(deniedRow.getAttempts()).isZero();
        assertThat(deniedRow.getIdempotencyKey()).startsWith("audit:");
        assertThat(deniedRow.getResultText()).contains("用户拒绝执行工具");

        ToolJournalTestSupport.FakeMapper fake2 = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService journal2 =
                new ToolInvocationJournalService(fake2.mapper(), props);
        ToolRegistry registry2 = new ToolRegistry();
        ProbeTool validated = new ProbeTool("memory_search", true, false,
                List.of(ToolResult.success("should-not-run")));
        validated.schema = "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"}},"
                + "\"required\":[\"query\"],\"additionalProperties\":false}";
        registry2.register(validated);
        DefaultToolExecutionService service2 = service(registry2, props, journal2, null);

        ToolResult invalid = service2.execute("memory_search", Map.of("query", 1), context("run-2"));
        assertThat(invalid.isError()).isTrue();
        assertThat(invalid.errorType()).isEqualTo(ToolErrorType.VALIDATION);
        assertThat(validated.calls.get()).isZero();
        assertThat(fake2.rows()).hasSize(1);
        assertThat(fake2.rows().get(0).getStatus()).isEqualTo("REJECTED");
        assertThat(fake2.rows().get(0).getErrorType()).isEqualTo("VALIDATION");
    }

    @Test
    void readOnlyAuditRecordsAttemptsAndDoesNotReuseCache() {
        HarnessProperties props = new HarnessProperties();
        props.setToolRetryBackoffMs(0);
        ToolJournalTestSupport.FakeMapper fake = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService journal = new ToolInvocationJournalService(fake.mapper(), props);
        ToolRegistry registry = new ToolRegistry();
        ProbeTool read = new ProbeTool("read_file", true, false,
                List.of(ToolResult.error("timeout", ToolErrorType.TRANSIENT),
                        ToolResult.success("content")));
        registry.register(read);
        DefaultToolExecutionService service = service(registry, props, journal, null);

        ToolResult first = service.execute("read_file", Map.of("path", "a.txt"), context("run-1"));
        ToolResult second = service.execute("read_file", Map.of("path", "a.txt"), context("run-1"));

        assertThat(first.isError()).isFalse();
        assertThat(first.output()).isEqualTo("content");
        assertThat(second.isError()).isFalse();
        assertThat(second.output()).isEqualTo("content");
        assertThat(read.calls.get()).isEqualTo(3);
        assertThat(fake.rows()).hasSize(2);
        ToolInvocationEntity audit = fake.rows().get(0);
        assertThat(audit.getStatus()).isEqualTo("SUCCEEDED");
        assertThat(audit.getAttempts()).isEqualTo(2);
        assertThat(audit.getIdempotencyKey()).startsWith("audit:");
        assertThat(fake.rows().get(1).getIdempotencyKey()).isNotEqualTo(audit.getIdempotencyKey());
    }

    @Test
    void concurrentSideEffectIsRejectedWhileRunning() throws Exception {
        HarnessProperties props = new HarnessProperties();
        ToolJournalTestSupport.FakeMapper fake = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService journal = new ToolInvocationJournalService(fake.mapper(), props);
        ToolRegistry registry = new ToolRegistry();
        ProbeTool write = new ProbeTool("bash", false, false, List.of(ToolResult.success("done")));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        write.onExecute = () -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        registry.register(write);
        DefaultToolExecutionService service = service(registry, props, journal, null);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ToolResult> first = pool.submit(() ->
                    service.execute("bash", Map.of("command", "echo hi"), context("run-1")));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            ToolResult duplicate = service.execute("bash",
                    Map.of("command", "echo hi"), context("run-1"));
            assertThat(duplicate.isError()).isTrue();
            assertThat(duplicate.errorType()).isEqualTo(ToolErrorType.BUSINESS);
            assertThat(duplicate.output()).contains("正在执行中");
            assertThat(write.calls.get()).isEqualTo(1);

            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS).isError()).isFalse();
            assertThat(fake.rows().get(0).getStatus()).isEqualTo("SUCCEEDED");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void journalDatabaseFailureIsBestEffortAndNeverBlocksTool() {
        HarnessProperties props = new HarnessProperties();
        ToolJournalTestSupport.FakeMapper fake = new ToolJournalTestSupport.FakeMapper();
        fake.failInserts = true;
        ToolInvocationJournalService journal = new ToolInvocationJournalService(fake.mapper(), props);
        ToolRegistry registry = new ToolRegistry();
        ProbeTool write = new ProbeTool("write_file", false, false, List.of(ToolResult.success("written")));
        registry.register(write);
        DefaultToolExecutionService service = service(registry, props, journal, null);

        ToolResult result = service.execute("write_file", Map.of("path", "a.txt"), context("run-1"));

        assertThat(result.isError()).isFalse();
        assertThat(result.output()).isEqualTo("written");
        assertThat(write.calls.get()).isEqualTo(1);
        assertThat(fake.rows()).isEmpty();
    }

    @Test
    void traceAndMetricsRecordAttemptsAndErrorTypeWithoutSensitiveArguments() {
        HarnessProperties props = new HarnessProperties();
        props.setToolRetryBackoffMs(0);
        ToolRegistry registry = new ToolRegistry();
        ProbeTool read = new ProbeTool("read_file", true, false,
                List.of(ToolResult.error("timeout", ToolErrorType.TRANSIENT),
                        ToolResult.success("content")));
        registry.register(read);
        ToolInvocationJournalService journal = new ToolInvocationJournalService(props);
        DefaultToolExecutionService service = service(registry, props, journal, null);
        TraceRecorder traceRecorder = mock(TraceRecorder.class);
        ChatMetrics chatMetrics = mock(ChatMetrics.class);
        ReflectionTestUtils.setField(service, "traceRecorder", traceRecorder);
        ReflectionTestUtils.setField(service, "chatMetrics", chatMetrics);

        Map<String, Object> args = new LinkedHashMap<>();
        args.put("path", "secret-token-value.txt");
        args.put("password", "supersecret-password");
        ToolResult result = service.execute("read_file", args, context("run-1"));

        assertThat(result.isError()).isFalse();
        ArgumentCaptor<Map<String, Object>> attrs = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("tool_call"), eq("read_file"), eq("ok"), anyLong(),
                attrs.capture());
        assertThat(attrs.getValue())
                .containsEntry("toolName", "read_file")
                .containsEntry("status", "ok")
                .containsEntry("attempts", 2)
                .containsEntry("retryable", true)
                .containsEntry("sideEffect", false);
        assertThat(attrs.getValue().toString())
                .doesNotContain("supersecret-password")
                .doesNotContain("secret-token-value");
        verify(chatMetrics).recordToolInvocation(eq("read_file"), eq("ok"), isNull(),
                eq(2), eq(true), anyLong());
    }

    static final class ProbeTool extends AbstractTool {
        private final boolean requiresApproval;
        private final List<ToolResult> outcomes;
        final AtomicInteger calls = new AtomicInteger();
        String schema;
        Runnable onExecute;

        ProbeTool(String name, boolean readOnly, boolean requiresApproval,
                  List<ToolResult> outcomes) {
            super(name, "journal probe", ToolCategory.FILE_IO, readOnly);
            this.requiresApproval = requiresApproval;
            this.outcomes = outcomes;
        }

        @Override
        public boolean requiresApproval() {
            return requiresApproval;
        }

        @Override
        public String inputSchema() {
            return schema;
        }

        @Override
        protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context) {
            int call = calls.incrementAndGet();
            if (onExecute != null) {
                onExecute.run();
            }
            if (outcomes == null || outcomes.isEmpty()) {
                return ToolResult.success("ok");
            }
            return outcomes.get(Math.min(call - 1, outcomes.size() - 1));
        }
    }
}
