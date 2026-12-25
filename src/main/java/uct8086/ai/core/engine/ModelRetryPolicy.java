package uct8086.ai.core.engine;

import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;

import uct8086.ai.core.config.HarnessProperties;

/**
 * Bounded retry policy for model API calls (sync and stream rounds).
 *
 * <p>Retries only happen for retryable provider errors: HTTP 408/429/5xx (or any 5xx),
 * timeouts (including reactor/netty timeout types), and connection reset/refused/closed
 * errors. Any other exception (business errors, parse errors, cancelled calls) is not
 * retried. The initial delay is {@code uct8086.ai.retry-delay-ms}, doubled after each
 * attempt (exponential backoff) and capped at {@link #MAX_DELAY_MS}.
 *
 * <p>Streaming callers must only retry while no chunk/output has been delivered for the
 * current round, so user-visible text is never duplicated.
 */
public final class ModelRetryPolicy {

    /** Upper bound for a single backoff sleep. */
    public static final long MAX_DELAY_MS = 60_000L;

    /** Injectable sleeper so tests can verify backoff without real waits. */
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    public static final Sleeper DEFAULT_SLEEPER = Thread::sleep;

    private final boolean enabled;
    private final int maxRetries;
    private final long baseDelayMs;
    private final Sleeper sleeper;

    public ModelRetryPolicy(boolean enabled, int maxRetries, long baseDelayMs) {
        this(enabled, maxRetries, baseDelayMs, DEFAULT_SLEEPER);
    }

    public ModelRetryPolicy(boolean enabled, int maxRetries, long baseDelayMs, Sleeper sleeper) {
        this.enabled = enabled;
        this.maxRetries = Math.max(0, maxRetries);
        this.baseDelayMs = Math.max(0L, baseDelayMs);
        this.sleeper = sleeper != null ? sleeper : DEFAULT_SLEEPER;
    }

    public static ModelRetryPolicy from(HarnessProperties properties) {
        return new ModelRetryPolicy(properties.isRetryEnabled(),
                properties.getMaxRetries(), properties.getRetryDelayMs());
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int maxRetries() {
        return maxRetries;
    }

    public long baseDelayMs() {
        return baseDelayMs;
    }

    /** Whether {@code error} may be retried after {@code attempt} retries already ran. */
    public boolean canRetry(Throwable error, int attempt, boolean cancelled) {
        return enabled && !cancelled && attempt < maxRetries && isRetryable(error);
    }

    /** Delay before retry number {@code attempt} (0-based): base * 2^attempt, capped. */
    public long delayForAttempt(int attempt) {
        if (baseDelayMs <= 0 || attempt <= 0) {
            return baseDelayMs;
        }
        int shift = Math.min(attempt, 20);
        long delay = baseDelayMs * (1L << shift);
        return delay <= 0 ? MAX_DELAY_MS : Math.min(delay, MAX_DELAY_MS);
    }

    public void sleep(long millis) throws InterruptedException {
        if (millis > 0) {
            sleeper.sleep(millis);
        }
    }

    /**
     * Conservative retryable-error classification. Walks the cause chain so wrapped
     * transport errors are still recognized.
     */
    public static boolean isRetryable(Throwable throwable) {
        java.util.List<Throwable> chain = new java.util.ArrayList<>();
        Throwable current = throwable;
        int depth = 0;
        while (current != null && depth++ < 12) {
            chain.add(current);
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
        }
        for (Throwable t : chain) {
            if (t instanceof CancellationException || t instanceof InterruptedException) {
                return false;
            }
        }
        for (Throwable t : chain) {
            if (isRetryableException(t)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isRetryableException(Throwable t) {
        if (t instanceof TimeoutException || t instanceof SocketTimeoutException
                || t instanceof ConnectException || t instanceof SocketException) {
            return true;
        }
        if (t instanceof HttpStatusCodeException statusException) {
            return isRetryableStatus(statusException.getStatusCode().value());
        }
        if (t instanceof ResourceAccessException) {
            // Connection/timeout wrapper; its cause is inspected by the caller's loop.
            return true;
        }
        String simpleName = t.getClass().getSimpleName();
        if (simpleName.contains("WebClientResponseException")
                || simpleName.contains("RestClientResponseException")) {
            Integer status = extractStatusCode(t);
            if (status != null) {
                return isRetryableStatus(status);
            }
        }
        if (simpleName.contains("Timeout") || simpleName.contains("PrematureClose")
                || simpleName.contains("ConnectionReset") || simpleName.contains("ConnectionClosed")
                || simpleName.contains("PrematurelyClosed")) {
            return true;
        }
        return matchesRetryableMessage(t.getMessage());
    }

    private static boolean isRetryableStatus(int status) {
        return status == 408 || status == 429 || status >= 500;
    }

    private static Integer extractStatusCode(Throwable t) {
        try {
            Object status = t.getClass().getMethod("getStatusCode").invoke(t);
            if (status == null) {
                return null;
            }
            if (status instanceof Integer value) {
                return value;
            }
            Object value = status.getClass().getMethod("value").invoke(status);
            return value instanceof Integer integer ? integer : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean matchesRetryableMessage(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        String normalized = message.toLowerCase(Locale.ROOT);
        return normalized.contains("too many requests")
                || normalized.contains("rate limit")
                || normalized.contains("rate_limit")
                || normalized.contains("service unavailable")
                || normalized.contains("bad gateway")
                || normalized.contains("gateway timeout")
                || normalized.contains("internal server error")
                || normalized.contains("request timeout")
                || normalized.contains("timed out")
                || normalized.contains("timeout")
                || normalized.contains("connection reset")
                || normalized.contains("connection refused")
                || normalized.contains("connection closed")
                || normalized.contains("broken pipe")
                || normalized.contains("prematurely closed")
                || normalized.contains("status code 429")
                || normalized.contains("status: 429")
                || normalized.contains("http 429")
                || normalized.contains("status code 502")
                || normalized.contains("status code 503")
                || normalized.contains("status code 504");
    }
}
