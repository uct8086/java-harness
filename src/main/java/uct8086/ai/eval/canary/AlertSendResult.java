package uct8086.ai.eval.canary;

/**
 * Outcome of one alert delivery attempt. {@code status} is one of
 * {@link #SENT}, {@link #FAILED}, {@link #DISABLED}; {@code error} is truncated to the
 * {@code eval_canary_event.webhook_error} column length (500).
 */
public record AlertSendResult(String status, String error) {

    public static final String SENT = "SENT";
    public static final String FAILED = "FAILED";
    public static final String DISABLED = "DISABLED";
    public static final int MAX_ERROR_CHARS = 500;

    public AlertSendResult {
        if (!SENT.equals(status) && !FAILED.equals(status) && !DISABLED.equals(status)) {
            String prefix = "invalid notifier status: " + status;
            error = error == null || error.isBlank() ? prefix : prefix + ": " + error;
            status = FAILED;
        }
        error = truncate(error, MAX_ERROR_CHARS);
    }

    public static AlertSendResult sent() {
        return new AlertSendResult(SENT, null);
    }

    public static AlertSendResult failed(String error) {
        return new AlertSendResult(FAILED, error == null || error.isBlank() ? "webhook failed" : error);
    }

    public static AlertSendResult disabled() {
        return new AlertSendResult(DISABLED, null);
    }

    public boolean isSent() {
        return SENT.equals(status);
    }

    public static String truncate(String value, int maxChars) {
        if (value == null || value.length() <= maxChars) {
            return value;
        }
        if (maxChars <= 0) {
            return "";
        }
        return value.substring(0, maxChars);
    }
}
