package uct8086.ai.rag.model;

/**
 * Thrown when a knowledge document/chunk does not exist or is not accessible to the
 * current user. Mapped to HTTP 404.
 */
public class KnowledgeNotFoundException extends RuntimeException {

    public KnowledgeNotFoundException(String message) {
        super(message);
    }
}
