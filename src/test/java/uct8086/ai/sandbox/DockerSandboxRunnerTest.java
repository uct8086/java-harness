package uct8086.ai.sandbox;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import uct8086.ai.core.config.HarnessProperties;

import static org.assertj.core.api.Assertions.assertThat;

class DockerSandboxRunnerTest {

    private static HarnessProperties.Sandbox defaultConfig() {
        return new HarnessProperties.Sandbox();
    }

    @Test
    void buildsHardenedDockerRunArgumentsWithOnlyWorkspaceMount(@TempDir Path base) throws Exception {
        HarnessProperties.Sandbox config = defaultConfig();
        DockerSandboxRunner runner = new DockerSandboxRunner(config);
        Path realBase = base.toRealPath();

        List<String> args = runner.buildDockerCommand("echo hi", realBase);
        String joined = String.join(" ", args);

        assertThat(args.get(0)).isEqualTo("docker");
        assertThat(args.get(1)).isEqualTo("run");
        assertThat(args).containsSequence("--rm");
        assertThat(args).containsSequence("--network", "none");
        assertThat(args).containsSequence("--read-only");
        assertThat(args).containsSequence("--tmpfs", "/tmp");
        assertThat(args).containsSequence("--cap-drop", "ALL");
        assertThat(args).containsSequence("--security-opt", "no-new-privileges");
        assertThat(args).containsSequence("--pids-limit", "128");
        assertThat(args).containsSequence("--memory", "512m");
        assertThat(args).containsSequence("--cpus", "1.0");
        assertThat(args).containsSequence("-v", realBase.toString() + ":/workspace");
        assertThat(args).containsSequence("-w", "/workspace");
        assertThat(args).containsSequence(config.getDockerImage(), "sh", "-lc", "echo hi");
        assertThat(joined).doesNotContain("docker.sock");
        // Only one bind mount: the workspace.
        assertThat(args.stream().filter("-v"::equals).count()).isEqualTo(1);
    }

    @Test
    void honorsNetworkReadOnlyAndLimitOverrides(@TempDir Path base) throws Exception {
        HarnessProperties.Sandbox config = defaultConfig();
        config.setNetworkEnabled(true);
        config.setReadOnlyRootfs(false);
        config.setMemoryLimit("");
        config.setCpus("");
        config.setPidsLimit(0);
        DockerSandboxRunner runner = new DockerSandboxRunner(config);

        List<String> args = runner.buildDockerCommand("echo hi", base.toRealPath());

        assertThat(args).doesNotContain("--network", "none", "--read-only", "--tmpfs",
                "--memory", "--cpus", "--pids-limit");
        assertThat(args).containsSequence("--cap-drop", "ALL");
        assertThat(args).containsSequence("-w", "/workspace");
    }

    @Test
    void dockerUnavailableFailsClosedWithoutExecutingOrFallingBack(@TempDir Path base) {
        HarnessProperties.Sandbox config = defaultConfig();
        config.setFallbackToProcess(false);
        AtomicBoolean executorCalled = new AtomicBoolean(false);
        AtomicBoolean fallbackCalled = new AtomicBoolean(false);
        DockerSandboxRunner runner = new DockerSandboxRunner(config,
                cmd -> {
                    fallbackCalled.set(true);
                    return SandboxCommandResult.success("fallback", 0, false, "process");
                },
                (cmd, cwd, env, timeout, mode) -> {
                    executorCalled.set(true);
                    return SandboxCommandResult.success("docker", 0, false, mode);
                },
                () -> false);

        SandboxCommandResult result = runner.execute(new SandboxCommand("echo hi", base, 5));

        assertThat(result.hasError()).isTrue();
        assertThat(result.error()).contains("Docker 沙箱不可用").contains("fail-closed");
        assertThat(executorCalled).isFalse();
        assertThat(fallbackCalled).isFalse();
    }

    @Test
    void dockerUnavailableFallsBackOnlyWhenExplicitlyConfigured(@TempDir Path base) {
        HarnessProperties.Sandbox config = defaultConfig();
        config.setFallbackToProcess(true);
        AtomicBoolean fallbackCalled = new AtomicBoolean(false);
        AtomicBoolean executorCalled = new AtomicBoolean(false);
        DockerSandboxRunner runner = new DockerSandboxRunner(config,
                cmd -> {
                    fallbackCalled.set(true);
                    return SandboxCommandResult.success("fallback-ok", 0, false, "process");
                },
                (cmd, cwd, env, timeout, mode) -> {
                    executorCalled.set(true);
                    return SandboxCommandResult.success("docker", 0, false, mode);
                },
                () -> false);

        SandboxCommandResult result = runner.execute(new SandboxCommand("echo hi", base, 5));

        assertThat(result.hasError()).isFalse();
        assertThat(result.output()).isEqualTo("fallback-ok");
        assertThat(result.mode()).isEqualTo("process-fallback");
        assertThat(fallbackCalled).isTrue();
        assertThat(executorCalled).isFalse();
    }

    @Test
    void dockerStartFailureFailsClosedByDefault(@TempDir Path base) {
        HarnessProperties.Sandbox config = defaultConfig();
        AtomicBoolean fallbackCalled = new AtomicBoolean(false);
        DockerSandboxRunner runner = new DockerSandboxRunner(config,
                cmd -> {
                    fallbackCalled.set(true);
                    return SandboxCommandResult.success("fallback", 0, false, "process");
                },
                (cmd, cwd, env, timeout, mode) -> SandboxCommandResult.error(mode, "Failed to start process: no docker"),
                () -> true);

        SandboxCommandResult result = runner.execute(new SandboxCommand("echo hi", base, 5));

        assertThat(result.hasError()).isTrue();
        assertThat(result.error()).contains("Docker 沙箱启动失败").contains("fail-closed");
        assertThat(fallbackCalled).isFalse();
    }

    @Test
    void dockerTimeoutIsCappedByConfiguredDockerTimeout(@TempDir Path base) {
        HarnessProperties.Sandbox config = defaultConfig();
        config.setDockerTimeoutSeconds(5);
        AtomicReference<List<String>> capturedCommand = new AtomicReference<>();
        AtomicReference<Integer> capturedTimeout = new AtomicReference<>();
        AtomicReference<Map<String, String>> capturedEnv = new AtomicReference<>();
        DockerSandboxRunner runner = new DockerSandboxRunner(config,
                cmd -> SandboxCommandResult.success("fallback", 0, false, "process"),
                (cmd, cwd, env, timeout, mode) -> {
                    capturedCommand.set(new ArrayList<>(cmd));
                    capturedEnv.set(env);
                    capturedTimeout.set(timeout);
                    return SandboxCommandResult.success("docker-ok", 0, false, mode);
                },
                () -> true);

        SandboxCommandResult result = runner.execute(new SandboxCommand("echo hi", base, 120));

        assertThat(result.hasError()).isFalse();
        assertThat(result.mode()).isEqualTo("docker");
        assertThat(result.output()).isEqualTo("docker-ok");
        assertThat(capturedTimeout.get()).isEqualTo(5);
        assertThat(String.join(" ", capturedCommand.get())).contains("--network none")
                .contains("sh -lc echo hi");
        // The host docker CLI process only gets the allow-listed environment.
        assertThat(capturedEnv.get().keySet())
                .allMatch(key -> {
                    String upper = key.toUpperCase(java.util.Locale.ROOT);
                    return upper.equals("PATH") || upper.equals("SYSTEMROOT") || upper.equals("COMSPEC")
                            || upper.equals("PATHEXT") || upper.equals("WINDIR")
                            || upper.equals("HOME") || upper.equals("TEMP") || upper.equals("TMP")
                            || upper.equals("LANG") || upper.equals("LC_ALL") || upper.equals("TERM");
                });
    }

    @Test
    void invalidImageOrDangerousDirectoryFailsClosed(@TempDir Path base) {
        HarnessProperties.Sandbox config = defaultConfig();
        config.setDockerImage("-bad image");
        AtomicInteger executions = new AtomicInteger();
        DockerSandboxRunner runner = new DockerSandboxRunner(config,
                cmd -> SandboxCommandResult.success("fallback", 0, false, "process"),
                (cmd, cwd, env, timeout, mode) -> {
                    executions.incrementAndGet();
                    return SandboxCommandResult.success("docker", 0, false, mode);
                },
                () -> true);

        SandboxCommandResult invalidImage = runner.execute(new SandboxCommand("echo hi", base, 5));
        assertThat(invalidImage.hasError()).isTrue();
        assertThat(invalidImage.error()).contains("Invalid sandbox docker image");
        assertThat(executions.get()).isZero();

        HarnessProperties.Sandbox good = defaultConfig();
        DockerSandboxRunner runner2 = new DockerSandboxRunner(good,
                cmd -> SandboxCommandResult.success("fallback", 0, false, "process"),
                (cmd, cwd, env, timeout, mode) -> {
                    executions.incrementAndGet();
                    return SandboxCommandResult.success("docker", 0, false, mode);
                },
                () -> true);
        SandboxCommandResult home = runner2.execute(new SandboxCommand(
                "echo hi", Path.of(System.getProperty("user.home")), 5));
        assertThat(home.hasError()).isTrue();
        assertThat(home.error()).contains("dangerous working directory");
        assertThat(executions.get()).isZero();
    }

    @Test
    void dockerAvailabilityProbeUsesInfoServerVersionTemplate() {
        assertThat(DockerSandboxRunner.probeCommand("docker"))
                .containsExactly("docker", "info", "--format", "{{.ServerVersion}}");
    }
}
