package uct8086.ai.sandbox;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uct8086.ai.core.config.HarnessProperties;

/**
 * Default hardened local-process sandbox (no OS-level isolation).
 *
 * <p>Guarantees:
 * <ul>
 *   <li>working directory resolved to its real path and locked (root/home/system dirs refused);</li>
 *   <li>inherited environment cleared; only allow-listed keys + minimal PATH/OS essentials passed;</li>
 *   <li>shell executed via argument list ({@code cmd.exe /c} on Windows, {@code bash -c} elsewhere)
 *       with hard timeout, bounded output and preserved exit-code semantics;</li>
 *   <li>the command string itself is still interpreted by the shell (pipes/redirects work);
 *       boundary = allow-list + dangerous-command checks from the permission layer + env/cwd
 *       lockdown. This is NOT a container/VM sandbox — use {@code mode=docker} for that.</li>
 * </ul>
 */
public class ProcessSandboxRunner implements SandboxCommandRunner {

    private static final Logger log = LoggerFactory.getLogger(ProcessSandboxRunner.class);

    private final HarnessProperties.Sandbox config;
    private final SandboxProcessExecutor executor;

    public ProcessSandboxRunner(HarnessProperties.Sandbox config) {
        this(config, new SystemSandboxProcessExecutor());
    }

    ProcessSandboxRunner(HarnessProperties.Sandbox config, SandboxProcessExecutor executor) {
        this.config = config != null ? config : new HarnessProperties.Sandbox();
        this.executor = executor != null ? executor : new SystemSandboxProcessExecutor();
    }

    @Override
    public String mode() {
        return "process";
    }

    @Override
    public SandboxCommandResult execute(SandboxCommand command) {
        if (command == null || command.command() == null || command.command().isBlank()) {
            return SandboxCommandResult.error(mode(), "Command must not be blank");
        }
        Path realWorkingDirectory;
        try {
            realWorkingDirectory = SandboxPaths.validateWorkingDirectory(command.workingDirectory());
        } catch (SandboxException e) {
            return SandboxCommandResult.error(mode(), e.getMessage());
        }
        List<String> args = shellCommand(command.command());
        Map<String, String> environment = SandboxEnvironment.hostEnvironment(config);
        int timeout = command.timeoutSeconds() > 0
                ? command.timeoutSeconds() : DEFAULT_TIMEOUT_SECONDS;
        log.debug("[SANDBOX] mode=process cwd={} timeout={}s", realWorkingDirectory, timeout);
        return executor.execute(args, realWorkingDirectory, environment, timeout, mode());
    }

    /** Build the host shell argument list (no string concatenation; OS-appropriate shell). */
    public static List<String> shellCommand(String command) {
        if (SandboxEnvironment.isWindows()) {
            return List.of("cmd.exe", "/c", command);
        }
        return List.of("bash", "-c", command);
    }
}
