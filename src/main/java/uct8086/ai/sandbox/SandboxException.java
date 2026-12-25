package uct8086.ai.sandbox;

/**
 * Raised when a sandbox command cannot be safely prepared/executed (invalid working
 * directory, dangerous mount, invalid docker configuration, ...). Runners convert it
 * to a fail-closed {@link SandboxCommandResult#error} result.
 */
public class SandboxException extends RuntimeException {
    public SandboxException(String message) {
        super(message);
    }
}
