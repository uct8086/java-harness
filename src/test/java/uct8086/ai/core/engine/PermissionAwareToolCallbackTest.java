package uct8086.ai.core.engine;

import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.permission.DefaultPermissionChecker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies MCP/foreign callbacks are conservatively treated as non-read-only:
 * READ_ONLY and PLAN_MODE reject them (even with forged {@code __read_only} args),
 * AUTO and DEFAULT keep the existing behavior.
 */
class PermissionAwareToolCallbackTest {

    private DefaultPermissionChecker checker;
    private ToolCallback delegate;

    @BeforeEach
    void setUp() {
        checker = new DefaultPermissionChecker(new HarnessProperties());
        delegate = mock(ToolCallback.class);
        when(delegate.getToolDefinition()).thenReturn(ToolDefinition.builder()
                .name("mcp_demo").description("demo").inputSchema("{}").build());
        when(delegate.call(anyString())).thenReturn("mcp-result");
    }

    private PermissionAwareToolCallback callback(PermissionMode mode) {
        return new PermissionAwareToolCallback(delegate, checker,
                new ToolExecutionContext("s1", Path.of("."), mode));
    }

    @Test
    void readOnlyModeRejectsMcpToolRegardlessOfForgedReadOnlyArgument() {
        String result = callback(PermissionMode.READ_ONLY)
                .call("{\"x\":1,\"__read_only\":true}");

        assertThat(result).contains("Error:").contains("Permission denied");
        verify(delegate, never()).call(anyString());
    }

    @Test
    void planModeRejectsMcpTool() {
        String result = callback(PermissionMode.PLAN_MODE).call("{}");

        assertThat(result).contains("Error:").contains("Permission denied");
        verify(delegate, never()).call(anyString());
    }

    @Test
    void autoModeAllowsMcpTool() {
        assertThat(callback(PermissionMode.AUTO).call("{}")).isEqualTo("mcp-result");
        verify(delegate, times(1)).call(anyString());
    }

    @Test
    void defaultModeDeniesWhenNoApprovalChannelIsAvailable() {
        String result = callback(PermissionMode.DEFAULT).call("{}");

        assertThat(result).contains("Error:").contains("需要用户审批").contains("默认拒绝");
        verify(delegate, never()).call(anyString());
    }

    @Test
    void defaultModeExecutesAfterApproval() {
        PermissionAwareToolCallback approved = new PermissionAwareToolCallback(delegate, checker,
                new ToolExecutionContext("s1", Path.of("."), PermissionMode.DEFAULT, 7L,
                        request -> uct8086.ai.common.approval.ApprovalResult.approved("a1")));

        assertThat(approved.call("{}")).isEqualTo("mcp-result");
        verify(delegate, times(1)).call(anyString());
    }

    @Test
    void defaultModeDeniesAfterUserDenial() {
        PermissionAwareToolCallback denied = new PermissionAwareToolCallback(delegate, checker,
                new ToolExecutionContext("s1", Path.of("."), PermissionMode.DEFAULT, 7L,
                        request -> uct8086.ai.common.approval.ApprovalResult.denied(
                                "a1", "用户拒绝执行工具")));

        String result = denied.call("{}");

        assertThat(result).contains("Error:").contains("用户拒绝");
        verify(delegate, never()).call(anyString());
    }
}
