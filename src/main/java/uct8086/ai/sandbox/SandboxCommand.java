package uct8086.ai.sandbox;

import java.nio.file.Path;

/**
 * One shell command to execute inside the configured sandbox.
 *
 * @param command        shell command line (interpreted by cmd.exe on Windows / sh -lc
 *                       in docker / bash -c locally)
 * @param workingDirectory workspace directory (locked to the real path; never root/home/system)
 * @param timeoutSeconds requested timeout (&lt;= 0 falls back to the runner default)
 */
public record SandboxCommand(String command, Path workingDirectory, int timeoutSeconds) {
}
