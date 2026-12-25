package uct8086.ai.common.enums;

/**
 * Classification of tool execution errors.
 *
 * <p>Only {@link #TRANSIENT} errors are eligible for automatic retry, and only for
 * read-only/idempotent tools that do not require approval. Every other classification
 * is non-retryable; {@link #UNKNOWN} is conservative and never retried.
 */
public enum ToolErrorType {
    /** Transient failure: timeout, connection reset/refused, HTTP 408/429/5xx, temporary IO. */
    TRANSIENT(true),
    /** Invalid arguments / schema / format / out-of-range values. */
    VALIDATION(false),
    /** Permission denied, path boundary violation, failed approval. */
    PERMISSION_DENIED(false),
    /** Requested resource does not exist. */
    NOT_FOUND(false),
    /** Business/domain rejection or conflict (non-retryable). */
    BUSINESS(false),
    /** Unexpected internal error. */
    INTERNAL(false),
    /** Unclassified error; conservatively non-retryable. */
    UNKNOWN(false);

    private final boolean retryable;

    ToolErrorType(boolean retryable) {
        this.retryable = retryable;
    }

    /** Whether this error type may be retried when the tool is read-only/idempotent. */
    public boolean isRetryable() {
        return retryable;
    }
}
