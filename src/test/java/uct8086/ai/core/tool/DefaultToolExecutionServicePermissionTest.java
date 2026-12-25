package uct8086.ai.core.tool;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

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
 * Verifies the full tool execution pipeline enforces READ_ONLY from tool metadata:
 * read-only tools run, write tools are rejected even with a forged {@code __read_only}
 * model argument, PLAN_MODE denies all, and AUTO allows all.
 */
class DefaultToolExecutionServicePermissionTest {

    private final AtomicBoolean readExecuted = new AtomicBoolean(false);
    private final AtomicBoolean writeExecuted = new AtomicBoolean(false);
    private DefaultToolExecutionService service;

    @BeforeEach
    void setUp() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ProbeTool("probe_read", true, readExecuted));
        registry.register(new ProbeTool("probe_write", false, writeExecuted));
        service = new DefaultToolExecutionService(registry,
                new DefaultPermissionChecker(new HarnessProperties()),
                new HookManager());
    }

    private static ToolExecutionContext context(PermissionMode mode) {
        return new ToolExecutionContext("s1", Path.of("."), mode);
    }

    @Test
    void readOnlyModeExecutesDeclaredReadOnlyTool() {
        ToolResult result = service.execute("probe_read", Map.of("x", 1),
                context(PermissionMode.READ_ONLY));

        assertThat(result.isError()).isFalse();
        assertThat(readExecuted).isTrue();
    }

    @Test
    void readOnlyModeRejectsWriteToolEvenWithForgedReadOnlyArgument() {
        assertThatThrownBy(() -> service.execute("probe_write",
                Map.of("__read_only", true), context(PermissionMode.READ_ONLY)))
                .isInstanceOf(PermissionDeniedException.class)
                .hasMessageContaining("not confirmed read-only");
        assertThat(writeExecuted).isFalse();
    }

    @Test
    void planModeDeniesReadOnlyAndWriteTools() {
        assertThatThrownBy(() -> service.execute("probe_read", Map.of(),
                context(PermissionMode.PLAN_MODE)))
                .isInstanceOf(PermissionDeniedException.class);
        assertThatThrownBy(() -> service.execute("probe_write", Map.of(),
                context(PermissionMode.PLAN_MODE)))
                .isInstanceOf(PermissionDeniedException.class);
        assertThat(readExecuted).isFalse();
        assertThat(writeExecuted).isFalse();
    }

    @Test
    void autoModeAllowsWriteTool() {
        service.execute("probe_write", Map.of(), context(PermissionMode.AUTO));

        assertThat(writeExecuted).isTrue();
    }

    @Test
    void defaultModeStillBlocksDeniedPathDespiteForgedReadOnlyArgument() {
        assertThatThrownBy(() -> service.execute("probe_write",
                Map.of("path", "/etc/passwd", "__read_only", true),
                context(PermissionMode.DEFAULT)))
                .isInstanceOf(PermissionDeniedException.class)
                .hasMessageContaining("Path denied");
        assertThat(writeExecuted).isFalse();
    }

    private static final class ProbeTool extends AbstractTool {
        private final AtomicBoolean executed;

        ProbeTool(String name, boolean readOnly, AtomicBoolean executed) {
            super(name, "probe tool", ToolCategory.FILE_IO, readOnly);
            this.executed = executed;
        }

        @Override
        protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context) {
            executed.set(true);
            return ToolResult.success("ok");
        }
    }
}
