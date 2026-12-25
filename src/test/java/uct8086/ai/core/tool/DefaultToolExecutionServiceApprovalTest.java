package uct8086.ai.core.tool;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uct8086.ai.common.approval.ApprovalRequest;
import uct8086.ai.common.approval.ApprovalResult;
import uct8086.ai.common.approval.ToolApprovalHandler;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.exception.PermissionDeniedException;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.hook.HookManager;
import uct8086.ai.core.permission.DefaultPermissionChecker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies DEFAULT-mode interactive approval in the tool execution pipeline: write
 * tools require approval from the per-request handler, denials/timeouts/missing
 * channels fail closed without executing, read-only tools are exempt, and
 * AUTO/PLAN_MODE semantics are unchanged.
 */
class DefaultToolExecutionServiceApprovalTest {

    private final AtomicBoolean writeExecuted = new AtomicBoolean(false);
    private final AtomicBoolean readExecuted = new AtomicBoolean(false);
    private final AtomicBoolean exemptExecuted = new AtomicBoolean(false);
    private DefaultToolExecutionService service;

    @BeforeEach
    void setUp() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ProbeWriteTool("probe_write", writeExecuted, false));
        registry.register(new ProbeWriteTool("probe_read", readExecuted, true));
        registry.register(new ProbeWriteTool("probe_exempt", exemptExecuted, false, true));
        service = new DefaultToolExecutionService(registry,
                new DefaultPermissionChecker(new HarnessProperties()),
                new HookManager());
    }

    private static ToolExecutionContext context(PermissionMode mode, ToolApprovalHandler handler) {
        return new ToolExecutionContext("s1", Path.of("."), mode, 7L, handler);
    }

    @Test
    void approvedWriteToolExecutesAndReceivesSanitizedArguments() {
        AtomicReference<ApprovalRequest> captured = new AtomicReference<>();
        ToolApprovalHandler handler = request -> {
            captured.set(request);
            return ApprovalResult.approved("approval-1");
        };

        ToolResult result = service.execute("probe_write",
                Map.of("path", "a.txt", "password", "top-secret"),
                context(PermissionMode.DEFAULT, handler));

        assertThat(result.isError()).isFalse();
        assertThat(writeExecuted).isTrue();
        assertThat(captured.get().toolName()).isEqualTo("probe_write");
        assertThat(captured.get().category()).isEqualTo("FILE_IO");
        assertThat(captured.get().userId()).isEqualTo(7L);
        assertThat(captured.get().sessionId()).isEqualTo("s1");
        assertThat(captured.get().arguments()).containsEntry("password", "***")
                .containsEntry("path", "a.txt");
    }

    @Test
    void deniedWriteToolReturnsToolResultErrorAndDoesNotExecute() {
        ToolResult result = service.execute("probe_write", Map.of("path", "a.txt"),
                context(PermissionMode.DEFAULT, request -> ApprovalResult.denied(
                        "approval-2", "用户拒绝执行工具 'probe_write'")));

        assertThat(result.isError()).isTrue();
        assertThat(result.output()).contains("用户拒绝执行工具 'probe_write'");
        assertThat(result.metadata()).containsEntry("approvalStatus", "DENIED");
        assertThat(writeExecuted).isFalse();
    }

    @Test
    void timeoutReturnsToolResultErrorAndDoesNotExecute() {
        ToolResult result = service.execute("probe_write", Map.of("path", "a.txt"),
                context(PermissionMode.DEFAULT, request -> ApprovalResult.timeout(
                        "approval-3", "审批超时（1 秒），已拒绝执行工具 'probe_write'")));

        assertThat(result.isError()).isTrue();
        assertThat(result.output()).contains("审批超时").contains("probe_write");
        assertThat(result.metadata()).containsEntry("approvalStatus", "TIMEOUT");
        assertThat(writeExecuted).isFalse();
    }

    @Test
    void missingApprovalChannelFailsClosed() {
        ToolResult result = service.execute("probe_write", Map.of("path", "a.txt"),
                new ToolExecutionContext("s1", Path.of("."), PermissionMode.DEFAULT));

        assertThat(result.isError()).isTrue();
        assertThat(result.output()).contains("没有审批通道").contains("默认拒绝");
        assertThat(writeExecuted).isFalse();
    }

    @Test
    void readOnlyToolIsExemptFromApprovalInDefaultMode() {
        ToolResult result = service.execute("probe_read", Map.of("path", "a.txt"),
                new ToolExecutionContext("s1", Path.of("."), PermissionMode.DEFAULT));

        assertThat(result.isError()).isFalse();
        assertThat(readExecuted).isTrue();
    }

    @Test
    void toolOverridingRequiresApprovalFalseIsExempt() {
        ToolResult result = service.execute("probe_exempt", Map.of(),
                new ToolExecutionContext("s1", Path.of("."), PermissionMode.DEFAULT));

        assertThat(result.isError()).isFalse();
        assertThat(exemptExecuted).isTrue();
    }

    @Test
    void autoModeExecutesWithoutCallingApprovalHandler() {
        AtomicBoolean handlerCalled = new AtomicBoolean(false);
        ToolApprovalHandler handler = request -> {
            handlerCalled.set(true);
            return ApprovalResult.denied("x", "should not be called");
        };

        ToolResult result = service.execute("probe_write", Map.of("path", "a.txt"),
                context(PermissionMode.AUTO, handler));

        assertThat(result.isError()).isFalse();
        assertThat(writeExecuted).isTrue();
        assertThat(handlerCalled).isFalse();
    }

    @Test
    void planModeStillDeniesEvenWithApprovingHandler() {
        assertThatThrownBy(() -> service.execute("probe_write", Map.of(),
                context(PermissionMode.PLAN_MODE,
                        request -> ApprovalResult.approved("approval-1"))))
                .isInstanceOf(PermissionDeniedException.class);
        assertThat(writeExecuted).isFalse();
    }

    private static final class ProbeWriteTool extends AbstractTool {
        private final AtomicBoolean executed;
        private final boolean requiresApproval;

        ProbeWriteTool(String name, AtomicBoolean executed, boolean readOnly) {
            this(name, executed, readOnly, false);
        }

        ProbeWriteTool(String name, AtomicBoolean executed, boolean readOnly,
                       boolean exemptFromApproval) {
            super(name, "probe tool", ToolCategory.FILE_IO, readOnly);
            this.executed = executed;
            this.requiresApproval = !exemptFromApproval;
        }

        @Override
        public boolean requiresApproval() {
            return requiresApproval && !isReadOnly();
        }

        @Override
        protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context) {
            executed.set(true);
            return ToolResult.success("ok");
        }
    }
}
