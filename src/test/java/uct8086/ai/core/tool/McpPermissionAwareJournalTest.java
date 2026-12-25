package uct8086.ai.core.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.engine.PermissionAwareToolCallback;
import uct8086.ai.core.permission.DefaultPermissionChecker;

/**
 * Verifies MCP/foreign tool callbacks use the same journal/idempotency and permission
 * behavior: duplicate side-effecting calls replay cached result, denials are journaled,
 * exceptions mark FAILED, and failures are never auto-retried.
 */
class McpPermissionAwareJournalTest {

    private static ToolCallback mcpDelegate(String name, String result) {
        ToolCallback delegate = mock(ToolCallback.class);
        when(delegate.getToolDefinition()).thenReturn(ToolDefinition.builder()
                .name(name).description("demo").inputSchema("{\"type\":\"object\"}").build());
        when(delegate.call(anyString())).thenReturn(result);
        return delegate;
    }

    private static ToolExecutionContext context(PermissionMode mode) {
        return new ToolExecutionContext("s1", Path.of("."), mode, 7L, null,
                "run-1", null, () -> false);
    }

    @Test
    void duplicateMcpCallReplaysCachedResultWithoutReexecuting() {
        HarnessProperties props = new HarnessProperties();
        ToolJournalTestSupport.FakeMapper fake = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService journal = new ToolInvocationJournalService(fake.mapper(), props);
        ToolCallback delegate = mcpDelegate("mcp_demo", "mcp-result");
        PermissionAwareToolCallback callback = new PermissionAwareToolCallback(delegate,
                new DefaultPermissionChecker(props), context(PermissionMode.AUTO), journal, props);

        String first = callback.call("{\"x\":1}");
        String second = callback.call("{\"x\":1}");

        assertThat(first).isEqualTo("mcp-result");
        assertThat(second).isEqualTo("mcp-result");
        verify(delegate, times(1)).call(anyString());
        assertThat(fake.rows()).hasSize(1);
        assertThat(fake.rows().get(0).getStatus()).isEqualTo("SUCCEEDED");
        assertThat(fake.rows().get(0).getToolName()).isEqualTo("mcp_demo");
        assertThat(fake.rows().get(0).getCategory()).isEqualTo("MCP");
        assertThat(fake.rows().get(0).getIdempotencyKey()).startsWith("idem:");
    }

    @Test
    void permissionAndApprovalDenialsAreJournaledAndNotExecuted() {
        HarnessProperties props = new HarnessProperties();
        ToolJournalTestSupport.FakeMapper fake = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService journal = new ToolInvocationJournalService(fake.mapper(), props);
        ToolCallback delegate = mcpDelegate("mcp_demo", "mcp-result");

        PermissionAwareToolCallback readOnlyDenied = new PermissionAwareToolCallback(delegate,
                new DefaultPermissionChecker(props), context(PermissionMode.READ_ONLY), journal, props);
        String denied = readOnlyDenied.call("{}");
        assertThat(denied).contains("Error:").contains("Permission denied")
                .contains("errorType=PERMISSION_DENIED").contains("retryable=false");
        verify(delegate, never()).call(anyString());
        assertThat(fake.rows()).hasSize(1);
        assertThat(fake.rows().get(0).getStatus()).isEqualTo("DENIED");
        assertThat(fake.rows().get(0).getErrorType()).isEqualTo("PERMISSION_DENIED");

        ToolJournalTestSupport.FakeMapper fake2 = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService journal2 =
                new ToolInvocationJournalService(fake2.mapper(), props);
        PermissionAwareToolCallback approvalDenied = new PermissionAwareToolCallback(delegate,
                new DefaultPermissionChecker(props), context(PermissionMode.DEFAULT),
                journal2, props);
        String approval = approvalDenied.call("{}");
        assertThat(approval).contains("Error:").contains("需要用户审批").contains("默认拒绝")
                .contains("errorType=PERMISSION_DENIED");
        verify(delegate, never()).call(anyString());
        assertThat(fake2.rows()).hasSize(1);
        assertThat(fake2.rows().get(0).getStatus()).isEqualTo("DENIED");
    }

    @Test
    void mcpExceptionMarksFailedAndIsNotRetried() {
        HarnessProperties props = new HarnessProperties();
        ToolJournalTestSupport.FakeMapper fake = new ToolJournalTestSupport.FakeMapper();
        ToolInvocationJournalService journal = new ToolInvocationJournalService(fake.mapper(), props);
        ToolCallback delegate = mock(ToolCallback.class);
        when(delegate.getToolDefinition()).thenReturn(ToolDefinition.builder()
                .name("mcp_flaky").description("demo").inputSchema("{}").build());
        when(delegate.call(anyString())).thenThrow(new RuntimeException("connection reset"));
        PermissionAwareToolCallback callback = new PermissionAwareToolCallback(delegate,
                new DefaultPermissionChecker(props), context(PermissionMode.AUTO), journal, props);

        assertThatThrownBy(() -> callback.call("{\"x\":1}"))
                .isInstanceOf(RuntimeException.class);
        String second = callback.call("{\"x\":1}");
        assertThat(second).contains("Error:").contains("此前未成功");

        verify(delegate, times(1)).call(anyString());
        assertThat(fake.rows()).hasSize(1);
        assertThat(fake.rows().get(0).getStatus()).isEqualTo("FAILED");
        assertThat(fake.rows().get(0).getErrorType()).isEqualTo("TRANSIENT");
    }
}
