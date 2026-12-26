package uct8086.ai.common.exception;

/**
 * Explicit failure of a manual context-summary rebuild (compression disabled, no
 * archivable messages, summary LLM/validation failure, lock contention or storage
 * unavailable). The previous summary row is never overwritten on failure.
 */
public class ContextCompressionException extends Uct8086Exception {

    public ContextCompressionException(String message) {
        super(message);
    }

    public ContextCompressionException(String message, Throwable cause) {
        super(message, cause);
    }
}
