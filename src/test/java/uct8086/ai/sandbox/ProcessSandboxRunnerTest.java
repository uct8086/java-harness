package uct8086.ai.sandbox;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import uct8086.ai.core.config.HarnessProperties;

import static org.assertj.core.api.Assertions.assertThat;

class ProcessSandboxRunnerTest {

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    @Test
    void buildsShellArgumentListWithoutConcatenatingIntoOneString() {
        List<String> args = ProcessSandboxRunner.shellCommand("echo hi && echo there");
        assertThat(args).hasSize(3);
        if (isWindows()) {
            assertThat(args).containsExactly("cmd.exe", "/c", "echo hi && echo there");
        } else {
            assertThat(args).containsExactly("bash", "-c", "echo hi && echo there");
        }
    }

    @Test
    void rejectsMissingWorkingDirectoryWithoutExecuting() {
        HarnessProperties.Sandbox config = new HarnessProperties.Sandbox();
        List<List<String>> launched = new ArrayList<>();
        ProcessSandboxRunner runner = new ProcessSandboxRunner(config,
                (cmd, cwd, env, timeout, mode) -> {
                    launched.add(cmd);
                    return SandboxCommandResult.success("ok", 0, false, mode);
                });

        SandboxCommandResult result = runner.execute(
                new SandboxCommand("echo hi", Path.of("definitely-missing-dir-xyz"), 5));

        assertThat(result.hasError()).isTrue();
        assertThat(result.error()).contains("does not exist");
        assertThat(launched).isEmpty();
    }

    @Test
    void rejectsHomeAndRootDirectoriesWithoutExecuting(@TempDir Path base) {
        HarnessProperties.Sandbox config = new HarnessProperties.Sandbox();
        List<List<String>> launched = new ArrayList<>();
        ProcessSandboxRunner runner = new ProcessSandboxRunner(config,
                (cmd, cwd, env, timeout, mode) -> {
                    launched.add(cmd);
                    return SandboxCommandResult.success("ok", 0, false, mode);
                });

        Path home = Path.of(System.getProperty("user.home"));
        if (Files.isDirectory(home)) {
            SandboxCommandResult homeResult = runner.execute(
                    new SandboxCommand("echo hi", home, 5));
            assertThat(homeResult.hasError()).isTrue();
            assertThat(homeResult.error()).contains("dangerous working directory");
        }
        Path root = base.toAbsolutePath().getRoot();
        SandboxCommandResult rootResult = runner.execute(
                new SandboxCommand("echo hi", root, 5));
        assertThat(rootResult.hasError()).isTrue();
        assertThat(launched).isEmpty();
    }

    @Test
    void clearsEnvironmentToAllowlistAndMandatoryPath(@TempDir Path base) {
        HarnessProperties.Sandbox config = new HarnessProperties.Sandbox();
        config.setEnvAllowlist(List.of("CUSTOM_TEST_VAR"));
        AtomicReference<Map<String, String>> capturedEnv = new AtomicReference<>();
        AtomicReference<List<String>> capturedCommand = new AtomicReference<>();
        AtomicReference<Integer> capturedTimeout = new AtomicReference<>();
        ProcessSandboxRunner runner = new ProcessSandboxRunner(config,
                (cmd, cwd, env, timeout, mode) -> {
                    capturedCommand.set(cmd);
                    capturedEnv.set(env);
                    capturedTimeout.set(timeout);
                    return SandboxCommandResult.success("ok", 0, false, mode);
                });

        SandboxCommandResult result = runner.execute(
                new SandboxCommand("echo hi", base, 7));

        assertThat(result.hasError()).isFalse();
        assertThat(result.mode()).isEqualTo("process");
        assertThat(capturedTimeout.get()).isEqualTo(7);
        assertThat(capturedCommand.get().get(0)).isEqualTo(isWindows() ? "cmd.exe" : "bash");
        Set<String> allowedUpper = Set.of(
                "PATH", "CUSTOM_TEST_VAR", "SYSTEMROOT", "COMSPEC", "PATHEXT", "WINDIR");
        assertThat(capturedEnv.get().keySet())
                .allMatch(key -> allowedUpper.contains(key.toUpperCase(Locale.ROOT)));
        String pathKey = capturedEnv.get().keySet().stream()
                .filter(k -> k.equalsIgnoreCase("PATH"))
                .findFirst().orElse(null);
        assertThat(pathKey).isNotNull();
    }

    @Test
    void executesRealCommandAndReturnsOutputAndExitCode(@TempDir Path base) {
        HarnessProperties.Sandbox config = new HarnessProperties.Sandbox();
        ProcessSandboxRunner runner = new ProcessSandboxRunner(config);
        String command = isWindows() ? "echo sandbox-ok" : "echo sandbox-ok";

        SandboxCommandResult result = runner.execute(new SandboxCommand(command, base, 10));

        assertThat(result.hasError()).isFalse();
        assertThat(result.timedOut()).isFalse();
        assertThat(result.exitCode()).isEqualTo(0);
        assertThat(result.output()).contains("sandbox-ok");
        assertThat(result.mode()).isEqualTo("process");
    }

    @Test
    void enforcesTimeoutOnLongRunningCommand(@TempDir Path base) {
        HarnessProperties.Sandbox config = new HarnessProperties.Sandbox();
        ProcessSandboxRunner runner = new ProcessSandboxRunner(config);
        String command = isWindows()
                ? "ping -n 6 127.0.0.1 > nul"
                : "sleep 5";
        long start = System.currentTimeMillis();

        SandboxCommandResult result = runner.execute(new SandboxCommand(command, base, 1));

        long elapsed = System.currentTimeMillis() - start;
        assertThat(result.timedOut()).isTrue();
        assertThat(result.hasError()).isFalse();
        assertThat(elapsed).isLessThan(4500L);
    }

    @Test
    void stdoutAndStderrAreMergedAndNonZeroExitCodeIsReturned(@TempDir Path base) {
        HarnessProperties.Sandbox config = new HarnessProperties.Sandbox();
        ProcessSandboxRunner runner = new ProcessSandboxRunner(config);
        String command = isWindows() ? "echo out & echo err 1>&2 & exit /b 3" : "echo out; echo err >&2; exit 3";

        SandboxCommandResult result = runner.execute(new SandboxCommand(command, base, 10));

        assertThat(result.exitCode()).isEqualTo(3);
        assertThat(result.output()).contains("out").contains("err");
    }
}
