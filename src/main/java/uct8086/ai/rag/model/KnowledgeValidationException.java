package uct8086.ai.rag.model;

/**
 * Thrown when a knowledge request is rejected by validation (blank content, oversized
 * content, invalid visibility, missing id, ...). Mapped to HTTP 400.
 */
public class KnowledgeValidationException extends RuntimeException {

    public KnowledgeValidationException(String message) {
        super(message);
    }
}
