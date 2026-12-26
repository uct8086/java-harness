package uct8086.ai.core.context;

/**
 * Raised when the summary LLM response is not a valid schema-conforming JSON object.
 * The {@code reason} is a short machine-readable code (never raw model content).
 */
public class ContextSummaryFormatException extends Exception {

    private final String reason;

    public ContextSummaryFormatException(String reason, String message) {
        super(message);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
