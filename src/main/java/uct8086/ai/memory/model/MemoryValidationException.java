package uct8086.ai.memory.model;

/**
 * Thrown when a memory write is rejected by validation (blank content, secret detected,
 * ownership violation, ...). Handled as HTTP 400 by {@code GlobalExceptionHandler}.
 */
public class MemoryValidationException extends RuntimeException {

    public MemoryValidationException(String message) {
        super(message);
    }
}
