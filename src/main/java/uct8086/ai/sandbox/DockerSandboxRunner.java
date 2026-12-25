package uct8086.ai.sandbox;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uct8086.ai.core.config.HarnessProperties;

/**
 * Optional container sandbox using the host {@code docker} CLI.
 *
 * <p>Command shape:
 * {@code docker run --rm --network none --read-only --tmpfs /tmp --cap-drop ALL
 * --security-opt no-new-privileges --pids-limit N --memory 512m --cpus 1.0
 * [-e KEY=VALUE ...] -v <workdir>:/workspace -w /workspace <image> sh -lc <command>}
 *
 * <p>Only the validated workspace directory is bind-mounted (never host sensitive
 * directories, never the docker socket). {@code network-enabled=true} omits
 * {@code --network none}; {@code read-only-rootfs=false} omits {@code --read-only}.
 *
 * <p>Failure policy: if the Docker CLI/daemon is unavailable (or the docker process
 * cannot start), the command is <b>not</b> executed and an error is returned
 * (fail-closed). Setting {@code uct8086.ai.sandbox.fallback-to-process=true} explicitly
 * enables falling back to the hardened process mode instead (default false).
 */
public class DockerSandboxRunner implements SandboxCommandRunner {

    private static final Logger log = LoggerFactory.getLogger(DockerSandboxRunner.class);

    private static final Pattern SAFE_IMAGE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._/:@-]*$");
    private static final Pattern MEMORY_PATTERN = Pattern.compile("^\\d+[bkmgBKMG]?$");
    private static final int PROBE_TIMEOUT_SECONDS = 3;

    private final HarnessProperties.Sandbox config;
    private final Function<SandboxCommand, SandboxCommandResult> fallbackRunner;
    private final SandboxProcessExecutor executor;
    private final BooleanSupplier dockerAvailable;

    public DockerSandboxRunner(HarnessProperties.Sandbox config) {
        this(config, new ProcessSandboxRunner(config)::execute,
                new SystemSandboxProcessExecutor(), null);
    }

    DockerSandboxRunner(HarnessProperties.Sandbox config,
                        Function<SandboxCommand, SandboxCommandResult> fallbackRunner,
                        SandboxProcessExecutor executor,
                        BooleanSupplier dockerAvailable) {
        this.config = config != null ? config : new HarnessProperties.Sandbox();
        this.fallbackRunner = fallbackRunner != null
                ? fallbackRunner : new ProcessSandboxRunner(this.config)::execute;
        this.executor = executor != null ? executor : new SystemSandboxProcessExecutor();
        this.dockerAvailable = dockerAvailable != null ? dockerAvailable : this::probeDocker;
    }

    @Override
    public String mode() {
        return "docker";
    }

    @Override
    public SandboxCommandResult execute(SandboxCommand command) {
        if (command == null || command.command() == null || command.command().isBlank()) {
            return SandboxCommandResult.error(mode(), "Command must not be blank");
        }
        if (!dockerAvailable.getAsBoolean()) {
            return fallbackOrError(command,
                    "Docker 沙箱不可用（docker CLI 或 Docker daemon 不可用）");
        }
        Path realWorkingDirectory;
        try {
            realWorkingDirectory = SandboxPaths.validateWorkingDirectory(command.workingDirectory());
        } catch (SandboxException e) {
            return SandboxCommandResult.error(mode(), e.getMessage());
        }
        List<String> dockerCommand;
        try {
            dockerCommand = buildDockerCommand(command.command(), realWorkingDirectory);
        } catch (SandboxException e) {
            return SandboxCommandResult.error(mode(), e.getMessage());
        }
        int requested = command.timeoutSeconds() > 0
                ? command.timeoutSeconds() : DEFAULT_TIMEOUT_SECONDS;
        int cap = config.getDockerTimeoutSeconds();
        int timeout = cap > 0 ? Math.min(requested, cap) : requested;
        Map<String, String> hostEnv = SandboxEnvironment.hostEnvironment(config);
        log.debug("[SANDBOX] mode=docker image={} cwd={} timeout={}s networkEnabled={} readOnlyRootfs={}",
                config.getDockerImage(), realWorkingDirectory, timeout,
                config.isNetworkEnabled(), config.isReadOnlyRootfs());
        SandboxCommandResult result = executor.execute(
                dockerCommand, realWorkingDirectory, hostEnv, timeout, mode());
        if (result.hasError()) {
            // The docker CLI itself could not start: the command never ran, so an explicit
            // fallback (if enabled) is safe. Default is fail-closed.
            return fallbackOrError(command, "Docker 沙箱启动失败：" + result.error());
        }
        return result;
    }

    /**
     * Build the full {@code docker run ...} argument list. Package/test visible. Throws
     * {@link SandboxException} if the configured image/limits are invalid.
     */
    List<String> buildDockerCommand(String shellCommand, Path realWorkingDirectory) {
        String image = config.getDockerImage() == null ? "" : config.getDockerImage().trim();
        if (image.isEmpty() || !SAFE_IMAGE.matcher(image).matches()) {
            throw new SandboxException("Invalid sandbox docker image: '" + image + "'");
        }
        String binary = config.getDockerBinary() == null ? "" : config.getDockerBinary().trim();
        if (binary.isEmpty()) {
            throw new SandboxException("Invalid sandbox docker binary (blank)");
        }
        Path workDir = SandboxPaths.validateWorkingDirectory(realWorkingDirectory);
        List<String> args = new ArrayList<>();
        args.add(binary);
        args.add("run");
        args.add("--rm");
        if (!config.isNetworkEnabled()) {
            args.add("--network");
            args.add("none");
        }
        if (config.isReadOnlyRootfs()) {
            args.add("--read-only");
            args.add("--tmpfs");
            args.add("/tmp");
        }
        args.add("--cap-drop");
        args.add("ALL");
        args.add("--security-opt");
        args.add("no-new-privileges");
        if (config.getPidsLimit() > 0) {
            args.add("--pids-limit");
            args.add(String.valueOf(config.getPidsLimit()));
        }
        String memory = config.getMemoryLimit() == null ? "" : config.getMemoryLimit().trim();
        if (!memory.isEmpty()) {
            if (!MEMORY_PATTERN.matcher(memory).matches()) {
                throw new SandboxException("Invalid sandbox memory limit: '" + memory + "'");
            }
            args.add("--memory");
            args.add(memory);
        }
        String cpus = config.getCpus() == null ? "" : config.getCpus().trim();
        if (!cpus.isEmpty()) {
            double parsed;
            try {
                parsed = Double.parseDouble(cpus);
            } catch (NumberFormatException e) {
                throw new SandboxException("Invalid sandbox cpus value: '" + cpus + "'");
            }
            if (parsed > 0) {
                args.add("--cpus");
                args.add(cpus);
            }
        }
        for (String assignment : SandboxEnvironment.dockerForwardEnvAssignments(config)) {
            args.add("-e");
            args.add(assignment);
        }
        // Only the validated workspace is mounted (read-write, needed for write_file/bash).
        args.add("-v");
        args.add(workDir.toString() + ":/workspace");
        args.add("-w");
        args.add("/workspace");
        args.add(image);
        args.add("sh");
        args.add("-lc");
        args.add(shellCommand);
        return args;
    }

    private SandboxCommandResult fallbackOrError(SandboxCommand command, String reason) {
        if (config.isFallbackToProcess()) {
            log.warn("[SANDBOX] {}; fallback-to-process=true, using hardened process mode", reason);
            SandboxCommandResult fallback = fallbackRunner.apply(command);
            return new SandboxCommandResult(
                    fallback.output(), fallback.exitCode(), fallback.timedOut(),
                    fallback.truncated(), "process-fallback", fallback.error());
        }
        log.warn("[SANDBOX] {}; fail-closed (command not executed). "
                + "Enable uct8086.ai.sandbox.fallback-to-process only if a process fallback is acceptable.",
                reason);
        return SandboxCommandResult.error(mode(), reason + "；fail-closed，未执行命令");
    }

    private boolean probeDocker() {
        String binary = config.getDockerBinary();
        if (binary == null || binary.isBlank()) {
            return false;
        }
        ProcessBuilder pb = new ProcessBuilder(probeCommand(binary.trim()));
        pb.redirectErrorStream(true);
        pb.environment().clear();
        pb.environment().putAll(SandboxEnvironment.hostEnvironment(config));
        Process process = null;
        try {
            process = pb.start();
            boolean finished = process.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (IOException e) {
            log.debug("[SANDBOX] docker probe failed: {}", e.getMessage());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    /** Argument list used to verify the Docker CLI + daemon are reachable. */
    static List<String> probeCommand(String binary) {
        return List.of(binary, "info", "--format", "{{.ServerVersion}}");
    }
}
