package uct8086.ai.common.exception;

/**
 * Session not found or not owned by the current user. Mapped to HTTP 404 by
 * {@code GlobalExceptionHandler} (same non-leaking style as knowledge/trace resources).
 */
public class SessionNotFoundException extends Uct8086Exception {

    public SessionNotFoundException(String message) {
        super(message);
    }
}
