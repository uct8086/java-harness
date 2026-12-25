package uct8086.ai.sandbox;

/**
 * Result of one sandboxed command execution. {@code error != null} means the command
 * was rejected or could not be started (fail-closed); {@code timedOut} means it was
 * killed after the timeout. {@code mode} is {@code process}, {@code docker} or
 * {@code process-fallback}.
 */
public record SandboxCommandResult(
        String output,
        int exitCode,
        boolean timedOut,
        boolean truncated,
        String mode,
        String error
) {
    public static SandboxCommandResult success(String output, int exitCode, boolean truncated, String mode) {
        return new SandboxCommandResult(output == null ? "" : output, exitCode, false, truncated, mode, null);
    }

    public static SandboxCommandResult timedOut(String output, int exitCode, boolean truncated, String mode) {
        return new SandboxCommandResult(output == null ? "" : output, exitCode, true, truncated, mode, null);
    }

    public static SandboxCommandResult error(String mode, String error) {
        return new SandboxCommandResult("", -1, false, false, mode, error);
    }

    public boolean hasError() {
        return error != null;
    }
}
