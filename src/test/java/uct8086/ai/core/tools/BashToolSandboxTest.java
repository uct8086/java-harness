package uct8086.ai.core.tools;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.sandbox.SandboxCommand;
import uct8086.ai.sandbox.SandboxCommandResult;
import uct8086.ai.sandbox.SandboxCommandRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies BashTool delegates to the configured SandboxCommandRunner and preserves
 * timeout/output-truncation/exit-code/error semantics.
 */
class BashToolSandboxTest {

    private static ToolExecutionContext ctx(Path workDir) {
        return new ToolExecutionContext("s1", workDir, PermissionMode.AUTO);
    }

    @Test
    void delegatesToRunnerWithTimeoutAndWorkingDirectory() {
        AtomicReference<SandboxCommand> captured = new AtomicReference<>();
        SandboxCommandRunner runner = new SandboxCommandRunner() {
            @Override
            public String mode() {
                return "process";
            }

            @Override
            public SandboxCommandResult execute(SandboxCommand command) {
                captured.set(command);
                return SandboxCommandResult.success("ok", 0, false, "process");
            }
        };
        BashTool tool = new BashTool(runner);
        Path workDir = Path.of("C:/workspace/demo");

        ToolResult result = tool.execute(Map.of("command", "echo hi", "timeout", 45), ctx(workDir));

        assertThat(result.isError()).isFalse();
        assertThat(result.output()).isEqualTo("ok");
        assertThat(result.metadata()).containsEntry("exitCode", 0)
                .containsEntry("sandboxMode", "process");
        assertThat(captured.get().command()).isEqualTo("echo hi");
        assertThat(captured.get().timeoutSeconds()).isEqualTo(45);
        assertThat(captured.get().workingDirectory()).isEqualTo(workDir);
    }

    @Test
    void nonZeroExitIsErrorWithExitCodeAndMergedOutput() {
        BashTool tool = new BashTool(fixed(SandboxCommandResult.success("boom", 3, false, "docker")));

        ToolResult result = tool.execute(Map.of("command", "false"), ctx(Path.of(".")));

        assertThat(result.isError()).isTrue();
        assertThat(result.output()).isEqualTo("boom");
        assertThat(result.metadata()).containsEntry("exitCode", 3)
                .containsEntry("sandboxMode", "docker");
    }

    @Test
    void timeoutAndTruncationPreserveLegacyMessages() {
        BashTool timeoutTool = new BashTool(fixed(
                SandboxCommandResult.timedOut("partial", -1, false, "process")));
        ToolResult timeout = timeoutTool.execute(Map.of("command", "sleep 9"), ctx(Path.of(".")));
        assertThat(timeout.isError()).isTrue();
        assertThat(timeout.output()).isEqualTo("Command timed out after 120 seconds");
        assertThat(timeout.metadata()).containsEntry("timedOut", true);

        BashTool truncatedTool = new BashTool(fixed(
                SandboxCommandResult.success("data", 0, true, "process")));
        ToolResult truncated = truncatedTool.execute(Map.of("command", "cat big"),
                ctx(Path.of(".")));
        assertThat(truncated.isError()).isFalse();
        assertThat(truncated.output()).endsWith(
                "...[output truncated at " + SandboxCommandRunner.MAX_OUTPUT_CHARS + " bytes]");
    }

    @Test
    void runnerErrorIsReturnedAsToolResultError() {
        BashTool tool = new BashTool(fixed(
                SandboxCommandResult.error("docker", "fail-closed：Docker 沙箱不可用")));

        ToolResult result = tool.execute(Map.of("command", "echo hi"), ctx(Path.of(".")));

        assertThat(result.isError()).isTrue();
        assertThat(result.output()).contains("Docker 沙箱不可用");
        assertThat(result.metadata()).containsEntry("sandboxMode", "docker");
    }

    @Test
    void nullWorkingDirectoryFallsBackToProcessCurrentDirectory() {
        AtomicReference<SandboxCommand> captured = new AtomicReference<>();
        SandboxCommandRunner runner = new SandboxCommandRunner() {
            @Override
            public String mode() {
                return "process";
            }

            @Override
            public SandboxCommandResult execute(SandboxCommand command) {
                captured.set(command);
                return SandboxCommandResult.success("", 0, false, "process");
            }
        };
        BashTool tool = new BashTool(runner);

        tool.execute(Map.of("command", "pwd"),
                new ToolExecutionContext("s1", null, PermissionMode.AUTO));

        assertThat(captured.get().workingDirectory())
                .isEqualTo(Path.of(System.getProperty("user.dir")));
    }

    private static SandboxCommandRunner fixed(SandboxCommandResult result) {
        return new SandboxCommandRunner() {
            @Override
            public String mode() {
                return result.mode();
            }

            @Override
            public SandboxCommandResult execute(SandboxCommand command) {
                return result;
            }
        };
    }
}
