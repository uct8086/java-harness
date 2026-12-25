package uct8086.ai.sandbox;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Starts one already-constructed argument-list process (no shell wrapping here) with
 * a cleared environment, bounded output and a hard timeout. Injectable so docker/process
 * command construction can be unit-tested without spawning real processes.
 */
@FunctionalInterface
public interface SandboxProcessExecutor {

    SandboxCommandResult execute(List<String> command,
                                 Path workingDirectory,
                                 Map<String, String> environment,
                                 int timeoutSeconds,
                                 String mode);
}
