package uct8086.ai.sandbox;

/**
 * Pluggable shell-command sandbox (uct8086.ai.sandbox.mode).
 */
public interface SandboxCommandRunner {

    /** Maximum output kept from one command (characters); excess is discarded/truncated. */
    int MAX_OUTPUT_CHARS = 1_048_576;

    /** Default per-command timeout in seconds when the request does not specify one. */
    int DEFAULT_TIMEOUT_SECONDS = 120;

    /** Effective implementation label ({@code process} or {@code docker}). */
    String mode();

    /**
     * Execute the command and return its bounded output / exit code / timeout status.
     * Implementations must fail closed ({@link SandboxCommandResult#error}) and never
     * execute a command outside the validated workspace.
     */
    SandboxCommandResult execute(SandboxCommand command);
}
