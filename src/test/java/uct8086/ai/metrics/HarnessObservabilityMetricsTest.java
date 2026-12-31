package uct8086.ai.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import uct8086.ai.common.approval.ApprovalResult;
import uct8086.ai.common.approval.ToolApprovalHandler;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.enums.ToolInvocationStatus;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.coordinator.registry.InMemorySubagentRegistry;
import uct8086.ai.coordinator.registry.SubagentRegistry;
import uct8086.ai.core.approval.ToolApprovalService;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.engine.AgentEngine;
import uct8086.ai.core.hook.HookManager;
import uct8086.ai.core.permission.DefaultPermissionChecker;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.core.tool.AbstractTool;
import uct8086.ai.core.tool.AgentTool;
import uct8086.ai.core.tool.DefaultToolExecutionService;
import uct8086.ai.core.tool.ToolInvocationEntity;
import uct8086.ai.core.tool.ToolInvocationJournalService;
import uct8086.ai.core.tool.ToolInvocationMapper;
import uct8086.ai.core.tool.ToolRegistry;
import uct8086.ai.core.tool.ToolRetryPolicy;
import uct8086.ai.core.tool.ToolSchemaValidator;

/**
 * Verifies the P1 observability metrics component and its instrumentation on real paths:
 * tool invocations/durations/errors/retries, approvals, agent loop limit normalization,
 * model retries, sub-agent events (spawn/terminal/cancel/depth rejection) and stale
 * journal cleanup counts. Uses {@link SimpleMeterRegistry} for real counter/timer values.
 */
class HarnessObservabilityMetricsTest {

    private static final class ProbeTool extends AbstractTool {
        @FunctionalInterface
        interface Body {
            ToolResult run() throws Exception;
        }

        private final Body body;
        private final String schema;

        ProbeTool(String name, ToolCategory category, boolean readOnly, Body body) {
            this(name, category, readOnly, null, body);
        }

        ProbeTool(String name, ToolCategory category, boolean readOnly, String schema, Body body) {
            super(name, "probe tool", category, readOnly);
            this.body = body;
            this.schema = schema;
        }

        @Override
        public String inputSchema() {
            return schema;
        }

        @Override
        protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context)
                throws Exception {
            return body.run();
        }
    }

    private static DefaultToolExecutionService service(ToolRegistry registry, HarnessProperties props,
                                                       HarnessObservabilityMetrics metrics) {
        ToolRetryPolicy policy = new ToolRetryPolicy(props.isToolRetryEnabled(),
                props.getToolRetryMaxAttempts(), props.getToolRetryBackoffMs(), millis -> { });
        DefaultToolExecutionService service = new DefaultToolExecutionService(registry,
                new DefaultPermissionChecker(props), new HookManager(), props,
                new ToolInvocationJournalService(props), new ToolSchemaValidator(), policy);
        service.setObservabilityMetrics(metrics);
        return service;
    }

    private static ToolExecutionContext autoContext() {
        return new ToolExecutionContext("s1", Path.of("."), PermissionMode.AUTO, 7L, null,
                "run-1", null, () -> false);
    }

    @Test
    void nullRegistryAndProviderAreSafeNoOps() {
        HarnessObservabilityMetrics nullMetrics = new HarnessObservabilityMetrics((SimpleMeterRegistry) null);
        nullMetrics.recordToolInvocation("bash", "SHELL", "success", null, 10);
        nullMetrics.recordToolRetry("bash", "success");
        nullMetrics.recordToolApproval("bash", "approved");
        nullMetrics.recordAgentLimit("MAX_TURNS");
        nullMetrics.recordModelRetry("success");
        nullMetrics.recordSubagentEvent("spawn", "success", "memory");
        nullMetrics.recordCanaryRun("passed");
        nullMetrics.recordStaleCleanup(3, false);
        nullMetrics.recordContextCompression("compressed", "deepseek-flash", 25, 120);
        nullMetrics.recordContextPreprocess("preprocessed", 2, 1, 150, 5);

        @SuppressWarnings("unchecked")
        ObjectProvider<io.micrometer.core.instrument.MeterRegistry> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        HarnessObservabilityMetrics providerMetrics = new HarnessObservabilityMetrics(provider);
        providerMetrics.recordCanaryRun("failed");

        assertThat(nullMetrics).isNotNull();
        assertThat(providerMetrics).isNotNull();
    }

    @Test
    void recordsControlledTagNamesAndValues() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        HarnessObservabilityMetrics metrics = new HarnessObservabilityMetrics(registry);

        metrics.recordToolInvocation("read_file", "FILE_IO", "success", null, 12);
        metrics.recordToolInvocation("bash", "SHELL", "error", "TRANSIENT", 34);
        metrics.recordToolRetry("read_file", "exhausted");
        metrics.recordToolApproval("bash", "denied");
        metrics.recordAgentLimit("MAX_TURNS");
        metrics.recordAgentLimit("MAX_TOOL_CALLS");
        metrics.recordAgentLimit("REQUEST_TOKENS");
        metrics.recordAgentLimit("REQUEST_COST");
        metrics.recordModelRetry("success");
        metrics.recordModelRetry("exhausted");
        metrics.recordModelRetry("not_retryable");
        metrics.recordSubagentEvent("spawn", "success", "memory");
        metrics.recordSubagentEvent("depth_rejected", "rejected", "redis");
        metrics.recordCanaryRun("passed");
        metrics.recordCanaryRun("timeout");
        metrics.recordStaleCleanup(4, false);
        metrics.recordStaleCleanup(0, true);

        assertThat(counter(registry, "uct8086.tool.invocations",
                "tool", "read_file", "category", "FILE_IO", "outcome", "success")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.tool.invocations",
                "tool", "bash", "category", "SHELL", "outcome", "error",
                "error_type", "TRANSIENT")).isEqualTo(1.0);
        Timer timer = registry.get("uct8086.tool.duration")
                .tags("tool", "bash", "category", "SHELL").timer();
        assertThat(timer).isNotNull();
        assertThat(timer.count()).isEqualTo(1L);
        assertThat(registry.get("uct8086.tool.error_types")
                .tags("tool", "bash", "error_type", "TRANSIENT").counter().count()).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.tool.retries",
                "tool", "read_file", "result", "exhausted")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.tool.approvals",
                "tool", "bash", "decision", "denied")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.agent.limits", "type", "max_turns")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.agent.limits", "type", "max_tool_calls")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.agent.limits", "type", "request_tokens")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.agent.limits", "type", "request_cost")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.agent.model_retries", "outcome", "success")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.agent.model_retries", "outcome", "exhausted")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.agent.model_retries", "outcome", "not_retryable")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.subagent.events",
                "action", "spawn", "outcome", "success", "mode", "memory")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.subagent.events",
                "action", "depth_rejected", "outcome", "rejected", "mode", "redis")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.eval.canary.runs", "outcome", "passed")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.eval.canary.runs", "outcome", "timeout")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.tool.invocation.stale_cleaned", "result", "ok"))
                .isEqualTo(4.0);
        assertThat(counter(registry, "uct8086.tool.invocation.stale_cleaned", "result", "error"))
                .isEqualTo(1.0);
    }

    @Test
    void toolSuccessFailureAndRetryAreInstrumentedOnRealExecutionPath() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        HarnessObservabilityMetrics metrics = new HarnessObservabilityMetrics(registry);
        HarnessProperties props = new HarnessProperties();
        props.setToolRetryMaxAttempts(2);
        props.setToolRetryBackoffMs(0);
        ToolRegistry tools = new ToolRegistry();
        tools.register(new ProbeTool("probe_ok", ToolCategory.FILE_IO, true,
                () -> ToolResult.success("ok")));
        int[] retryCalls = {0};
        tools.register(new ProbeTool("probe_retry", ToolCategory.FILE_IO, true, () -> {
            retryCalls[0]++;
            return retryCalls[0] == 1
                    ? ToolResult.error("connection reset", ToolErrorType.TRANSIENT)
                    : ToolResult.success("recovered");
        }));
        tools.register(new ProbeTool("probe_fail", ToolCategory.FILE_IO, true,
                () -> ToolResult.error("timeout", ToolErrorType.TRANSIENT)));
        DefaultToolExecutionService service = service(tools, props, metrics);

        assertThat(service.execute("probe_ok", Map.of("x", 1), autoContext()).isError()).isFalse();
        assertThat(service.execute("probe_retry", Map.of("x", 1), autoContext()).isError()).isFalse();
        assertThat(service.execute("probe_fail", Map.of("x", 1), autoContext()).isError()).isTrue();

        assertThat(counter(registry, "uct8086.tool.invocations",
                "tool", "probe_ok", "category", "FILE_IO", "outcome", "success")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.tool.invocations",
                "tool", "probe_retry", "category", "FILE_IO", "outcome", "success")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.tool.retries",
                "tool", "probe_retry", "result", "success")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.tool.invocations",
                "tool", "probe_fail", "category", "FILE_IO", "outcome", "error",
                "error_type", "TRANSIENT")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.tool.retries",
                "tool", "probe_fail", "result", "exhausted")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.tool.error_types",
                "tool", "probe_fail", "error_type", "TRANSIENT")).isEqualTo(1.0);
        assertThat(registry.get("uct8086.tool.duration")
                .tags("tool", "probe_ok", "category", "FILE_IO").timer().count()).isEqualTo(1L);
        assertThat(registry.get("uct8086.tool.duration")
                .tags("tool", "probe_fail", "category", "FILE_IO").timer().count()).isEqualTo(1L);
    }

    @Test
    void validationRejectionAndApprovalDecisionsAreInstrumented() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        HarnessObservabilityMetrics metrics = new HarnessObservabilityMetrics(registry);
        HarnessProperties props = new HarnessProperties();
        ToolRegistry tools = new ToolRegistry();
        tools.register(new ProbeTool("probe_schema", ToolCategory.FILE_IO, true,
                "{\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"string\"}},"
                        + "\"required\":[\"x\"],\"additionalProperties\":false}",
                () -> ToolResult.success("ok")));
        tools.register(new ProbeTool("probe_write", ToolCategory.FILE_IO, false,
                () -> ToolResult.success("written")));
        DefaultToolExecutionService service = service(tools, props, metrics);

        ToolResult invalid = service.execute("probe_schema", Map.of(), autoContext());
        assertThat(invalid.isError()).isTrue();
        assertThat(invalid.errorType()).isEqualTo(ToolErrorType.VALIDATION);
        assertThat(counter(registry, "uct8086.tool.invocations",
                "tool", "probe_schema", "category", "FILE_IO", "outcome", "rejected",
                "error_type", "VALIDATION")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.tool.error_types",
                "tool", "probe_schema", "error_type", "VALIDATION")).isEqualTo(1.0);

        ToolExecutionContext deniedCtx = new ToolExecutionContext("s1", Path.of("."),
                PermissionMode.DEFAULT, 7L, request -> ApprovalResult.denied("a1", "denied"));
        ToolResult denied = service.execute("probe_write", Map.of("path", "a"), deniedCtx);
        assertThat(denied.isError()).isTrue();
        assertThat(counter(registry, "uct8086.tool.approvals",
                "tool", "probe_write", "decision", "requested")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.tool.approvals",
                "tool", "probe_write", "decision", "denied")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.tool.invocations",
                "tool", "probe_write", "category", "FILE_IO", "outcome", "denied",
                "error_type", "PERMISSION_DENIED")).isEqualTo(1.0);

        ToolExecutionContext timeoutCtx = new ToolExecutionContext("s1", Path.of("."),
                PermissionMode.DEFAULT, 7L, request -> ApprovalResult.timeout("a2", "timeout"));
        assertThat(service.execute("probe_write", Map.of("path", "a"), timeoutCtx).isError()).isTrue();
        assertThat(counter(registry, "uct8086.tool.approvals",
                "tool", "probe_write", "decision", "timeout")).isEqualTo(1.0);

        ToolExecutionContext cancelledCtx = new ToolExecutionContext("s1", Path.of("."),
                PermissionMode.DEFAULT, 7L, request -> ApprovalResult.cancelled("a3", "cancelled"));
        assertThat(service.execute("probe_write", Map.of("path", "a"), cancelledCtx).isError()).isTrue();
        assertThat(counter(registry, "uct8086.tool.approvals",
                "tool", "probe_write", "decision", "cancelled")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.tool.invocations",
                "tool", "probe_write", "category", "FILE_IO", "outcome", "cancelled",
                "error_type", "PERMISSION_DENIED")).isEqualTo(1.0);

        ToolExecutionContext approvedCtx = new ToolExecutionContext("s1", Path.of("."),
                PermissionMode.DEFAULT, 7L, request -> ApprovalResult.approved("a4"));
        assertThat(service.execute("probe_write", Map.of("path", "a"), approvedCtx).isError()).isFalse();
        assertThat(counter(registry, "uct8086.tool.approvals",
                "tool", "probe_write", "decision", "approved")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.tool.invocations",
                "tool", "probe_write", "category", "FILE_IO", "outcome", "success")).isEqualTo(1.0);
    }

    @Test
    void staleJournalCleanupCountsRecoveredRowsAndErrors() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        HarnessObservabilityMetrics metrics = new HarnessObservabilityMetrics(registry);
        HarnessProperties props = new HarnessProperties();
        ToolInvocationMapper mapper = mock(ToolInvocationMapper.class);
        ToolInvocationEntity stale = new ToolInvocationEntity();
        stale.setId(1L);
        stale.setStatus(ToolInvocationStatus.RUNNING.name());
        stale.setStartedAt(LocalDateTime.now().minusHours(2));
        when(mapper.findStaleRunning(any(LocalDateTime.class), anyInt()))
                .thenReturn(List.of(stale), List.of());
        when(mapper.markStaleRunningFailed(anyLong(), anyString(), anyString(), anyString(),
                any(LocalDateTime.class), anyLong())).thenReturn(1);
        ToolInvocationJournalService journal = new ToolInvocationJournalService(mapper, props);
        journal.setObservabilityMetrics(metrics);

        assertThat(journal.cleanupStaleInvocations()).isEqualTo(1);
        assertThat(counter(registry, "uct8086.tool.invocation.stale_cleaned", "result", "ok"))
                .isEqualTo(1.0);

        when(mapper.findStaleRunning(any(LocalDateTime.class), anyInt()))
                .thenThrow(new RuntimeException("db down"));
        assertThat(journal.cleanupStaleInvocations()).isZero();
        assertThat(counter(registry, "uct8086.tool.invocation.stale_cleaned", "result", "error"))
                .isEqualTo(1.0);
    }

    @Test
    void subagentRegistryAndDepthRejectionEmitEvents() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        HarnessObservabilityMetrics metrics = new HarnessObservabilityMetrics(registry);
        InMemorySubagentRegistry subagents = new InMemorySubagentRegistry(metrics);

        SubagentRegistry.SubagentState state = subagents.reserve(7L, "worker", "role", "task", 1, "main");
        subagents.bindSession(state, "sub-session");
        subagents.markCompleted(state, "done");

        SubagentRegistry.SubagentState second = subagents.reserve(7L, "worker2", "role", "task", 1, "main");
        subagents.markStopped(second);

        assertThat(counter(registry, "uct8086.subagent.events",
                "action", "spawn", "outcome", "success", "mode", "memory")).isEqualTo(2.0);
        assertThat(counter(registry, "uct8086.subagent.events",
                "action", "terminal", "outcome", "completed", "mode", "memory")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.subagent.events",
                "action", "cancel", "outcome", "stopped", "mode", "memory")).isEqualTo(1.0);

        HarnessProperties props = new HarnessProperties();
        props.getOrchestration().setMaxSubagentDepth(2);
        @SuppressWarnings("unchecked")
        ObjectProvider<AgentEngine> engineProvider = mock(ObjectProvider.class);
        SessionManager sessionManager = mock(SessionManager.class);
        AgentTool agentTool = new AgentTool(engineProvider, sessionManager, subagents, props);
        agentTool.setObservabilityMetrics(metrics);
        ToolExecutionContext deep = new ToolExecutionContext("s1", Path.of("."),
                PermissionMode.AUTO, 7L, null, "run-1", null, () -> false, 2, "deep");
        ToolResult result = agentTool.execute(Map.of(
                "name", "child", "role", "r", "task", "t"), deep);
        assertThat(result.isError()).isTrue();
        assertThat(counter(registry, "uct8086.subagent.events",
                "action", "depth_rejected", "outcome", "rejected", "mode", "memory"))
                .isEqualTo(1.0);
    }

    @Test
    void toolApprovalServiceRemainsFunctionalWithMetricsBean() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        HarnessObservabilityMetrics metrics = new HarnessObservabilityMetrics(registry);
        ToolApprovalService approvalService = new ToolApprovalService(new HarnessProperties());
        // Approval metrics are recorded in the execution pipeline (DefaultToolExecutionService)
        // which observes the final ApprovalResult, including decisions made via this service.
        assertThat(approvalService.maxPending()).isEqualTo(100);
        assertThat(metrics).isNotNull();
    }

    @Test
    void contextCompressionRecordsOutcomeModelDurationAndSummaryTokens() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        HarnessObservabilityMetrics metrics = new HarnessObservabilityMetrics(registry);

        metrics.recordContextCompression("compressed", "deepseek-flash", 1234, 345);
        metrics.recordContextCompression("compressed", "deepseek-flash", 100, 55);
        metrics.recordContextCompression("skipped", null, 2, 0);
        metrics.recordContextCompression("validation_failed", "deepseek-flash", 80, 0);
        metrics.recordContextCompression("unknown-outcome", "model with spaces", 1, 0);

        assertThat(counter(registry, "uct8086.context.compression",
                "outcome", "compressed", "model", "deepseek-flash")).isEqualTo(2.0);
        assertThat(counter(registry, "uct8086.context.compression",
                "outcome", "skipped", "model", "unknown")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.context.compression",
                "outcome", "validation_failed", "model", "deepseek-flash")).isEqualTo(1.0);
        // unknown outcome is normalized to a safe low-cardinality fallback
        assertThat(counter(registry, "uct8086.context.compression",
                "outcome", "unknown", "model", "model_with_spaces")).isEqualTo(1.0);

        Timer compressedTimer = registry.get("uct8086.context.compression.duration")
                .tags("outcome", "compressed", "model", "deepseek-flash").timer();
        assertThat(compressedTimer).isNotNull();
        assertThat(compressedTimer.count()).isEqualTo(2L);
        assertThat(compressedTimer.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS))
                .isEqualTo(1334.0);
        assertThat(registry.get("uct8086.context.compression.summary_tokens")
                .tag("outcome", "compressed").counter().count()).isEqualTo(400.0);
        assertThat(registry.find("uct8086.context.compression.summary_tokens")
                .tag("outcome", "skipped").counter()).isNull();
    }

    @Test
    void contextPreprocessRecordsOutcomeActionsSavedTokensAndDuration() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        HarnessObservabilityMetrics metrics = new HarnessObservabilityMetrics(registry);

        metrics.recordContextPreprocess("preprocessed", 2, 1, 150, 40);
        metrics.recordContextPreprocess("skipped", 0, 0, 0, 2);
        metrics.recordContextPreprocess("noop", 0, 0, 0, 1);
        metrics.recordContextPreprocess("unknown-outcome", 0, 0, 0, 1);

        assertThat(counter(registry, "uct8086.context.preprocess",
                "outcome", "preprocessed")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.context.preprocess",
                "outcome", "skipped")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.context.preprocess",
                "outcome", "noop")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.context.preprocess",
                "outcome", "unknown")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.context.preprocess.messages",
                "action", "cleared")).isEqualTo(2.0);
        assertThat(counter(registry, "uct8086.context.preprocess.messages",
                "action", "folded")).isEqualTo(1.0);
        assertThat(counter(registry, "uct8086.context.preprocess.saved_tokens",
                "outcome", "preprocessed")).isEqualTo(150.0);
        Timer timer = registry.get("uct8086.context.preprocess.duration")
                .tag("outcome", "preprocessed").timer();
        assertThat(timer).isNotNull();
        assertThat(timer.count()).isEqualTo(1L);
        assertThat(timer.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS))
                .isEqualTo(40.0);
    }

    private static double counter(SimpleMeterRegistry registry, String name, String... tags) {
        Counter counter = registry.get(name).tags(tags).counter();
        assertThat(counter).as("counter %s tags %s", name, java.util.Arrays.toString(tags))
                .isNotNull();
        return counter.count();
    }
}
