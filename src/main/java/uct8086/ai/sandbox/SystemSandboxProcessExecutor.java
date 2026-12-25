package uct8086.ai.sandbox;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Default {@link SandboxProcessExecutor}: starts the argument list directly (no host
 * shell), clears the inherited environment and only passes the provided map, captures
 * bounded output on a daemon reader thread, enforces a hard timeout and kills the
 * process tree on expiry.
 */
public class SystemSandboxProcessExecutor implements SandboxProcessExecutor {

    private static final Logger log = LoggerFactory.getLogger(SystemSandboxProcessExecutor.class);

    @Override
    public SandboxCommandResult execute(List<String> command, Path workingDirectory,
                                        Map<String, String> environment, int timeoutSeconds,
                                        String mode) {
        if (command == null || command.isEmpty()) {
            return SandboxCommandResult.error(mode, "Empty command");
        }
        if (workingDirectory == null || !Files.isDirectory(workingDirectory)) {
            return SandboxCommandResult.error(mode,
                    "Working directory does not exist or is not a directory: " + workingDirectory);
        }
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workingDirectory.toFile());
        pb.redirectErrorStream(true);
        pb.environment().clear();
        if (environment != null) {
            pb.environment().putAll(environment);
        }
        int effectiveTimeout = timeoutSeconds > 0 ? timeoutSeconds : SandboxCommandRunner.DEFAULT_TIMEOUT_SECONDS;
        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            return SandboxCommandResult.error(mode, "Failed to start process: " + e.getMessage());
        }
        BoundedOutputReader reader = new BoundedOutputReader(
                process.getInputStream(), SandboxCommandRunner.MAX_OUTPUT_CHARS);
        Thread readerThread = new Thread(reader::read, "uct8086-sandbox-reader-" + System.nanoTime());
        readerThread.setDaemon(true);
        readerThread.start();
        try {
            boolean finished = process.waitFor(effectiveTimeout, TimeUnit.SECONDS);
            if (!finished) {
                destroyProcessTree(process);
                try {
                    process.waitFor(1, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                joinQuietly(readerThread, 1000);
                return SandboxCommandResult.timedOut(reader.output(), -1, reader.truncated(), mode);
            }
            int exitCode = process.exitValue();
            joinQuietly(readerThread, 2000);
            if (readerThread.isAlive()) {
                try {
                    process.getInputStream().close();
                } catch (IOException ignored) {
                }
                joinQuietly(readerThread, 200);
            }
            return SandboxCommandResult.success(reader.output(), exitCode, reader.truncated(), mode);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            destroyProcessTree(process);
            return SandboxCommandResult.error(mode, "Command interrupted");
        } finally {
            if (process.isAlive()) {
                destroyProcessTree(process);
            }
        }
    }

    private static void destroyProcessTree(Process process) {
        try {
            process.descendants().forEach(handle -> {
                try {
                    handle.destroyForcibly();
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
        process.destroyForcibly();
    }

    private static void joinQuietly(Thread thread, long millis) {
        try {
            thread.join(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
