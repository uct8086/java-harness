package uct8086.ai.common.enums;

/**
 * Execution mode for the shell command sandbox (uct8086.ai.sandbox.mode).
 *
 * <ul>
 *   <li>{@link #PROCESS} — hardened local process execution (default): working
 *       directory locked to the configured workspace, environment cleared to the
 *       allow-list, timeout + bounded output. Not an OS-level sandbox.</li>
 *   <li>{@link #DOCKER} — run each command in an ephemeral container via the host
 *       {@code docker} CLI (no network, read-only rootfs, dropped capabilities,
 *       workdir mounted at {@code /workspace}). Requires a reachable Docker daemon.</li>
 * </ul>
 */
public enum SandboxMode {
    PROCESS,
    DOCKER
}
