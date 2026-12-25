package uct8086.ai.core.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.exception.PermissionDeniedException;
import uct8086.ai.common.model.PermissionResult;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.engine.AgentLoopGuard;
import uct8086.ai.core.engine.AgentLoopStats;
import uct8086.ai.core.engine.HarnessToolCallbackAdapter;
import uct8086.ai.core.engine.TraceContextToolCallback;
import uct8086.ai.core.hook.HookManager;
import uct8086.ai.core.permission.DefaultPermissionChecker;
import uct8086.ai.core.permission.PermissionChecker;

/**
 * Verifies tool-level retry semantics: read-only transient retries with bounded
 * exponential backoff, writes/approval tools never retry, non-retryable/cancelled calls
 * stop, retries re-run permission checks, and P0-1 max-tool-calls counts logical calls.
 */
class ToolRetryExecutionTest {

    private static ToolExecutionContext autoContext(String sessionId) {
        return new ToolExecutionContext(sessionId, Path.of("."), PermissionMode.AUTO);
    }

    private static DefaultToolExecutionService service(ToolRegistry registry,
                                                        HarnessProperties props,
                                                        PermissionChecker checker,
                                                        List<Long> sleepCalls,
                                                        ToolInvocationJournalService journal) {
        ToolRetryPolicy policy = new ToolRetryPolicy(props.isToolRetryEnabled(),
                props.getToolRetryMaxAttempts(), props.getToolRetryBackoffMs(),
                millis -> sleepCalls.add(millis));
        return new DefaultToolExecutionService(registry, checker, new HookManager(), props,
                journal, new ToolSchemaValidator(), policy);
    }

    private static ToolInvocationJournalService noopJournal() {
        return new ToolInvocationJournalService(new HarnessProperties());
    }

    @Test
    void readOnlyTransientFailureRetriesAndSucceedsWithBackoff() {
        HarnessProperties props = new HarnessProperties();
        props.setToolRetryMaxAttempts(2);
        props.setToolRetryBackoffMs(200);
        List<Long> sleeps = new ArrayList<>();
        ToolRegistry registry = new ToolRegistry();
        ScriptedTool tool = new ScriptedTool("probe_read", true, false,
                List.of(ToolResult.error("connection reset", ToolErrorType.TRANSIENT),
                        ToolResult.success("ok")));
        registry.register(tool);
        DefaultToolExecutionService service = service(registry, props,
                new DefaultPermissionChecker(props), sleeps, noopJournal());

        ToolResult result = service.execute("probe_read", Map.of("x", 1), autoContext("s1"));

        assertThat(result.isError()).isFalse();
        assertThat(result.output()).isEqualTo("ok");
        assertThat(tool.calls()).isEqualTo(2);
        assertThat(sleeps).containsExactly(200L);
    }

    @Test
    void readOnlyThrownIOExceptionIsClassifiedTransientAndRetried() {
        HarnessProperties props = new HarnessProperties();
        List<Long> sleeps = new ArrayList<>();
        ToolRegistry registry = new ToolRegistry();
        ScriptedTool tool = new ScriptedTool("probe_io", true, false, List.of());
        tool.throwOnFirst = new IOException("connection reset by peer");
        registry.register(tool);
        DefaultToolExecutionService service = service(registry, props,
                new DefaultPermissionChecker(props), sleeps, noopJournal());

        ToolResult result = service.execute("probe_io", Map.of(), autoContext("s1"));

        assertThat(result.isError()).isFalse();
        assertThat(result.output()).isEqualTo("ok");
        assertThat(tool.calls()).isEqualTo(2);
        assertThat(sleeps).containsExactly(200L);
    }

    @Test
    void backoffDoublesAndCapsAtTwoSeconds() {
        HarnessProperties props = new HarnessProperties();
        props.setToolRetryMaxAttempts(4);
        props.setToolRetryBackoffMs(200);
        List<Long> sleeps = new ArrayList<>();
        ToolRegistry registry = new ToolRegistry();
        ScriptedTool tool = new ScriptedTool("probe_read", true, false,
                List.of(ToolResult.error("timeout", ToolErrorType.TRANSIENT)));
        registry.register(tool);
        DefaultToolExecutionService service = service(registry, props,
                new DefaultPermissionChecker(props), sleeps, noopJournal());

        ToolResult result = service.execute("probe_read", Map.of(), autoContext("s1"));

        assertThat(result.isError()).isTrue();
        assertThat(tool.calls()).isEqualTo(4);
        assertThat(sleeps).containsExactly(200L, 400L, 800L);

        ToolRetryPolicy capped = new ToolRetryPolicy(true, 10, 200);
        assertThat(capped.backoffMillis(0)).isEqualTo(200L);
        assertThat(capped.backoffMillis(3)).isEqualTo(1600L);
        assertThat(capped.backoffMillis(4)).isEqualTo(2000L);
        assertThat(capped.backoffMillis(20)).isEqualTo(2000L);
    }

    @Test
    void writeToolTransientFailureIsNeverRetried() {
        HarnessProperties props = new HarnessProperties();
        List<Long> sleeps = new ArrayList<>();
        ToolRegistry registry = new ToolRegistry();
        ScriptedTool tool = new ScriptedTool("probe_write", false, false,
                List.of(ToolResult.error("connection reset", ToolErrorType.TRANSIENT),
                        ToolResult.success("should-not-run")));
        registry.register(tool);
        DefaultToolExecutionService service = service(registry, props,
                new DefaultPermissionChecker(props), sleeps, noopJournal());

        ToolResult result = service.execute("probe_write", Map.of("path", "a.txt"),
                autoContext("s1"));

        assertThat(result.isError()).isTrue();
        assertThat(tool.calls()).isEqualTo(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void readOnlyToolRequiringApprovalIsNotRetriedAndApprovalDenialNotRetried() {
        HarnessProperties props = new HarnessProperties();
        List<Long> sleeps = new ArrayList<>();
        ToolRegistry registry = new ToolRegistry();
        ScriptedTool tool = new ScriptedTool("probe_approval", true, true,
                List.of(ToolResult.error("timeout", ToolErrorType.TRANSIENT),
                        ToolResult.success("should-not-run")));
        registry.register(tool);
        DefaultToolExecutionService service = service(registry, props,
                new DefaultPermissionChecker(props), sleeps, noopJournal());

        AtomicInteger approvals = new AtomicInteger();
        ToolResult denied = service.execute("probe_approval", Map.of(),
                new ToolExecutionContext("s1", Path.of("."), PermissionMode.DEFAULT, 7L,
                        request -> {
                            approvals.incrementAndGet();
                            return uct8086.ai.common.approval.ApprovalResult.denied(
                                    "a1", "用户拒绝执行工具");
                        }));

        assertThat(denied.isError()).isTrue();
        assertThat(tool.calls()).isZero();
        assertThat(approvals.get()).isEqualTo(1);
        assertThat(sleeps).isEmpty();

        // Even when approved, a read-only tool that requires approval is not auto-retried.
        ToolResult approved = service.execute("probe_approval", Map.of(),
                new ToolExecutionContext("s1", Path.of("."), PermissionMode.DEFAULT, 7L,
                        request -> uct8086.ai.common.approval.ApprovalResult.approved("a2")));
        assertThat(approved.isError()).isTrue();
        assertThat(tool.calls()).isEqualTo(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void nonRetryableErrorTypesAreNotRetried() {
        for (ToolErrorType type : List.of(ToolErrorType.VALIDATION,
                ToolErrorType.PERMISSION_DENIED, ToolErrorType.NOT_FOUND,
                ToolErrorType.BUSINESS, ToolErrorType.INTERNAL, ToolErrorType.UNKNOWN)) {
            HarnessProperties props = new HarnessProperties();
            List<Long> sleeps = new ArrayList<>();
            ToolRegistry registry = new ToolRegistry();
            ScriptedTool tool = new ScriptedTool("probe_read", true, false,
                    List.of(ToolResult.error("failure " + type, type),
                            ToolResult.success("should-not-run")));
            registry.register(tool);
            DefaultToolExecutionService service = service(registry, props,
                    new DefaultPermissionChecker(props), sleeps, noopJournal());

            ToolResult result = service.execute("probe_read", Map.of(), autoContext("s1"));

            assertThat(result.isError()).as("type %s", type).isTrue();
            assertThat(result.errorType()).isEqualTo(type);
            assertThat(tool.calls()).as("type %s", type).isEqualTo(1);
            assertThat(sleeps).as("type %s", type).isEmpty();
        }
    }

    @Test
    void permissionDenialIsNotRetriedAndRetriesReRunPermissionCheck() {
        HarnessProperties props = new HarnessProperties();
        List<Long> sleeps = new ArrayList<>();
        ToolRegistry registry = new ToolRegistry();
        ScriptedTool write = new ScriptedTool("probe_write", false, false,
                List.of(ToolResult.success("should-not-run")));
        registry.register(write);
        DefaultToolExecutionService service = service(registry, props,
                new DefaultPermissionChecker(props), sleeps, noopJournal());

        assertThatThrownBy(() -> service.execute("probe_write", Map.of(),
                new ToolExecutionContext("s1", Path.of("."), PermissionMode.READ_ONLY)))
                .isInstanceOf(PermissionDeniedException.class);
        assertThat(write.calls()).isZero();
        assertThat(sleeps).isEmpty();

        // Retry must pass the same permission check again: a revocation on attempt 2 stops it.
        ToolRegistry retryRegistry = new ToolRegistry();
        ScriptedTool read = new ScriptedTool("probe_read", true, false,
                List.of(ToolResult.error("timeout", ToolErrorType.TRANSIENT),
                        ToolResult.success("should-not-run")));
        retryRegistry.register(read);
        PermissionChecker checker = mock(PermissionChecker.class);
        when(checker.check(anyString(), anyMap(), any(), anyBoolean()))
                .thenReturn(PermissionResult.allowed(), PermissionResult.denied("permission revoked"));
        DefaultToolExecutionService retryService = service(retryRegistry, props, checker,
                sleeps, noopJournal());

        assertThatThrownBy(() -> retryService.execute("probe_read", Map.of(), autoContext("s1")))
                .isInstanceOf(PermissionDeniedException.class)
                .hasMessageContaining("permission revoked");
        assertThat(read.calls()).isEqualTo(1);
    }

    @Test
    void cancelFlagOrInterruptedSleepStopsFurtherRetries() {
        HarnessProperties props = new HarnessProperties();
        List<Long> sleeps = new ArrayList<>();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        ToolRegistry registry = new ToolRegistry();
        ScriptedTool tool = new ScriptedTool("probe_cancel", true, false,
                List.of(ToolResult.error("timeout", ToolErrorType.TRANSIENT),
                        ToolResult.success("should-not-run")));
        tool.onCall = () -> cancelled.set(true);
        registry.register(tool);
        DefaultToolExecutionService service = service(registry, props,
                new DefaultPermissionChecker(props), sleeps, noopJournal());
        ToolExecutionContext context = autoContext("s1").withCancelled(cancelled::get);

        ToolResult result = service.execute("probe_cancel", Map.of(), context);

        assertThat(result.isError()).isTrue();
        assertThat(tool.calls()).isEqualTo(1);
        assertThat(sleeps).isEmpty();

        // InterruptedException during backoff aborts retry and restores interrupt flag.
        ToolRegistry registry2 = new ToolRegistry();
        ScriptedTool tool2 = new ScriptedTool("probe_interrupt", true, false,
                List.of(ToolResult.error("timeout", ToolErrorType.TRANSIENT),
                        ToolResult.success("should-not-run")));
        registry2.register(tool2);
        ToolRetryPolicy interruptPolicy = new ToolRetryPolicy(true, 2, 200, millis -> {
            throw new InterruptedException("stop");
        });
        DefaultToolExecutionService service2 = new DefaultToolExecutionService(registry2,
                new DefaultPermissionChecker(props), new HookManager(), props, noopJournal(),
                new ToolSchemaValidator(), interruptPolicy);
        try {
            ToolResult interrupted = service2.execute("probe_interrupt", Map.of(), autoContext("s1"));
            assertThat(interrupted.isError()).isTrue();
            assertThat(interrupted.metadata()).containsEntry("retryAborted", "interrupted");
            assertThat(tool2.calls()).isEqualTo(1);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void retryDoesNotDoubleCountMaxToolCallsLogicalInvocation() {
        HarnessProperties props = new HarnessProperties();
        props.setMaxToolCalls(1);
        props.setRequestMaxTokens(0);
        props.setRequestMaxCost(0);
        props.setToolRetryMaxAttempts(2);
        props.setToolRetryBackoffMs(1);
        ToolRegistry registry = new ToolRegistry();
        ScriptedTool tool = new ScriptedTool("probe_read", true, false,
                List.of(ToolResult.error("timeout", ToolErrorType.TRANSIENT),
                        ToolResult.success("retried-ok")));
        registry.register(tool);
        List<Long> sleeps = new ArrayList<>();
        DefaultToolExecutionService service = service(registry, props,
                new DefaultPermissionChecker(props), sleeps, noopJournal());
        ToolExecutionContext context = new ToolExecutionContext("s1", Path.of("."),
                PermissionMode.AUTO, 7L, null, "run-1", null, () -> false);
        ToolCallback adapter = new HarnessToolCallbackAdapter(tool, service, context);
        AgentLoopStats stats = new AgentLoopStats();
        AgentLoopGuard guard = AgentLoopGuard.forRequest(props, stats, () -> false, 10L);
        ToolCallback callback = new TraceContextToolCallback(adapter, null, stats, guard);

        String first = callback.call("{}");
        String second = callback.call("{}");

        assertThat(first).isEqualTo("retried-ok");
        assertThat(tool.calls()).isEqualTo(2);
        assertThat(sleeps).containsExactly(1L);
        assertThat(stats.toolCalls()).isEqualTo(1);
        assertThat(second).contains("Error:").contains("max-tool-calls=1");
        assertThat(tool.calls()).isEqualTo(2);
        assertThat(guard.limit()).isEqualTo(AgentLoopGuard.Limit.MAX_TOOL_CALLS);
    }

    @Test
    void retryDisabledExecutesOnce() {
        HarnessProperties props = new HarnessProperties();
        props.setToolRetryEnabled(false);
        List<Long> sleeps = new ArrayList<>();
        ToolRegistry registry = new ToolRegistry();
        ScriptedTool tool = new ScriptedTool("probe_read", true, false,
                List.of(ToolResult.error("timeout", ToolErrorType.TRANSIENT),
                        ToolResult.success("should-not-run")));
        registry.register(tool);
        DefaultToolExecutionService service = service(registry, props,
                new DefaultPermissionChecker(props), sleeps, noopJournal());

        ToolResult result = service.execute("probe_read", Map.of(), autoContext("s1"));

        assertThat(result.isError()).isTrue();
        assertThat(tool.calls()).isEqualTo(1);
        assertThat(sleeps).isEmpty();
    }

    static final class ScriptedTool extends AbstractTool {
        private final List<ToolResult> outcomes;
        private final boolean requiresApproval;
        private final AtomicInteger calls = new AtomicInteger();
        private final ToolErrorType explicitType;
        IOException throwOnFirst;
        Runnable onCall;

        ScriptedTool(String name, boolean readOnly, boolean requiresApproval,
                     List<ToolResult> outcomes) {
            super(name, "scripted probe tool", ToolCategory.FILE_IO, readOnly);
            this.requiresApproval = requiresApproval;
            this.outcomes = outcomes;
            this.explicitType = null;
        }

        @Override
        public boolean requiresApproval() {
            return requiresApproval;
        }

        int calls() {
            return calls.get();
        }

        @Override
        protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context)
                throws Exception {
            int call = calls.incrementAndGet();
            if (onCall != null) {
                onCall.run();
            }
            if (call == 1 && throwOnFirst != null) {
                throw throwOnFirst;
            }
            if (outcomes == null || outcomes.isEmpty()) {
                return ToolResult.success("ok");
            }
            return outcomes.get(Math.min(call - 1, outcomes.size() - 1));
        }
    }
}
