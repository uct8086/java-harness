package uct8086.ai.core.tools;

/**
 * Raised when a file-tool target escapes the configured working directory (via
 * {@code ..}, an absolute path outside the workspace, or a symbolic link).
 */
public class WorkspaceBoundaryException extends RuntimeException {
    public WorkspaceBoundaryException(String message) {
        super(message);
    }
}
