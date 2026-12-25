package uct8086.ai.core.tools;

import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.tool.AbstractTool;
import uct8086.ai.core.tool.ToolErrorClassifier;
import uct8086.ai.core.tool.ToolSchemas;
import uct8086.ai.sandbox.SandboxCommand;
import uct8086.ai.sandbox.SandboxCommandResult;
import uct8086.ai.sandbox.SandboxCommandRunner;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Tool for executing shell commands.
 * Maps to OpenHarness's Bash tool. The actual process/container execution is delegated
 * to the configured {@link SandboxCommandRunner} (hardened process mode by default,
 * optional Docker container mode). Permission checks (allow-list / dangerous commands)
 * still run before execution in {@code DefaultPermissionChecker}, and in DEFAULT mode
 * executable tools require explicit user approval.
 */
@Component
public class BashTool extends AbstractTool {

    private final SandboxCommandRunner sandboxRunner;

    public BashTool(SandboxCommandRunner sandboxRunner) {
        super("bash",
              "Execute a shell command and return the output. Use for running scripts, building, testing, etc.",
              ToolCategory.SHELL, false);
        this.sandboxRunner = sandboxRunner;
    }

    @Override
    public String inputSchema() {
        return ToolSchemas.bash();
    }

    @Override
    protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context) throws Exception {
        String command = requireString(arguments, "command");
        if (command.isBlank()) {
            return ToolResult.error("Command must not be blank", ToolErrorType.VALIDATION);
        }
        if (command.indexOf('\0') >= 0) {
            return ToolResult.error("Command must not contain NUL bytes", ToolErrorType.VALIDATION);
        }
        int timeoutSeconds = 120;
        Object timeoutArg = arguments.get("timeout");
        if (timeoutArg != null) {
            Integer parsed = parseIntegerStrict(timeoutArg);
            if (parsed == null) {
                return ToolResult.error("Argument 'timeout' must be an integer",
                        ToolErrorType.VALIDATION);
            }
            if (parsed < 1 || parsed > 600) {
                return ToolResult.error("Argument 'timeout' must be between 1 and 600 seconds",
                        ToolErrorType.VALIDATION);
            }
            timeoutSeconds = parsed;
        }

        Path workingDirectory = context.workingDirectory() != null
                ? context.workingDirectory()
                : Path.of(System.getProperty("user.dir"));
        SandboxCommandResult result = sandboxRunner.execute(
                new SandboxCommand(command, workingDirectory, timeoutSeconds));
        String mode = result.mode();
        if (result.hasError()) {
            ToolErrorType type = ToolErrorClassifier.effectiveType(null, result.error());
            return ToolResult.error(result.error(), type, Map.of(
                    "sandboxMode", mode == null ? "" : mode));
        }
        String output = result.output() == null ? "" : result.output();
        if (result.truncated()) {
            output += "\n...[output truncated at " + SandboxCommandRunner.MAX_OUTPUT_CHARS + " bytes]";
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("sandboxMode", mode == null ? "" : mode);
        if (result.timedOut()) {
            metadata.put("timedOut", true);
            return ToolResult.error("Command timed out after " + timeoutSeconds + " seconds",
                    ToolErrorType.TRANSIENT, metadata);
        }
        int exitCode = result.exitCode();
        metadata.put("exitCode", exitCode);
        if (exitCode != 0) {
            return ToolResult.error(output, ToolErrorType.BUSINESS, metadata);
        }
        return ToolResult.success(output, metadata);
    }

    private static Integer parseIntegerStrict(Object raw) {
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.rint(d)) {
                return null;
            }
            return n.intValue();
        }
        try {
            return Integer.parseInt(raw.toString().trim());
        } catch (Exception e) {
            return null;
        }
    }
}
