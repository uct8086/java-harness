package uct8086.ai.core.tool;

import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.config.HarnessProperties;

/**
 * Bounded retry policy for read-only/idempotent tool executions.
 *
 * <p>Configuration ({@code uct8086.ai.tool-retry-*}):
 * <ul>
 *   <li>{@code tool-retry-enabled} (default {@code true})</li>
 *   <li>{@code tool-retry-max-attempts} (default {@code 2}) — <b>total attempts</b>
 *       including the initial attempt. {@code 1} means no retries; values are clamped
 *       to {@code 1..10}.</li>
 *   <li>{@code tool-retry-backoff-ms} (default {@code 200}) — exponential backoff
 *       {@code base * 2^retryIndex}, capped at {@link #MAX_BACKOFF_MS} (2s).</li>
 * </ul>
 *
 * <p>Only {@link ToolErrorType#TRANSIENT} failures of tools that are declared
 * read-only AND do not require approval are retried. Write/side-effecting tools are
 * never retried automatically by this batch. The sleeper is injectable so tests can
 * assert backoff durations without waiting.
 */
public final class ToolRetryPolicy {

    /** Hard cap for one backoff sleep. */
    public static final long MAX_BACKOFF_MS = 2_000L;
    /** Hard cap for configured total attempts. */
    public static final int MAX_ATTEMPTS_CAP = 10;

    /** Injectable sleeper (same pattern as {@code ModelRetryPolicy}). */
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    public static final Sleeper DEFAULT_SLEEPER = Thread::sleep;

    private final boolean enabled;
    private final int maxAttempts;
    private final long baseBackoffMs;
    private final Sleeper sleeper;

    public ToolRetryPolicy(boolean enabled, int maxAttempts, long baseBackoffMs) {
        this(enabled, maxAttempts, baseBackoffMs, DEFAULT_SLEEPER);
    }

    public ToolRetryPolicy(boolean enabled, int maxAttempts, long baseBackoffMs, Sleeper sleeper) {
        this.enabled = enabled;
        int normalizedAttempts = maxAttempts < 1 ? 1 : Math.min(maxAttempts, MAX_ATTEMPTS_CAP);
        this.maxAttempts = normalizedAttempts;
        this.baseBackoffMs = Math.max(0L, baseBackoffMs);
        this.sleeper = sleeper != null ? sleeper : DEFAULT_SLEEPER;
    }

    public static ToolRetryPolicy from(HarnessProperties properties) {
        HarnessProperties safe = properties != null ? properties : new HarnessProperties();
        return new ToolRetryPolicy(safe.isToolRetryEnabled(),
                safe.getToolRetryMaxAttempts(), safe.getToolRetryBackoffMs());
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** Total allowed physical attempts (including the first), clamped to 1..10. */
    public int maxAttempts() {
        return maxAttempts;
    }

    public long baseBackoffMs() {
        return baseBackoffMs;
    }

    /**
     * Whether a failed attempt should be retried.
     *
     * @param retryEligible tool is read-only and does not require approval
     * @param result        last tool result (must be an error)
     * @param attemptsDone  physical attempts already performed
     * @param cancelled     run/thread cancellation flag
     */
    public boolean canRetry(boolean retryEligible, ToolResult result, int attemptsDone,
                            boolean cancelled) {
        if (!enabled || !retryEligible || cancelled) {
            return false;
        }
        if (attemptsDone >= maxAttempts) {
            return false;
        }
        if (result == null || !result.isError()) {
            return false;
        }
        ToolErrorType type = result.errorType();
        return type != null && type.isRetryable();
    }

    /**
     * Delay before retry number {@code retryIndex} (0 = delay between attempt 1 and 2):
     * {@code base * 2^retryIndex}, capped at {@link #MAX_BACKOFF_MS}.
     */
    public long backoffMillis(int retryIndex) {
        if (baseBackoffMs <= 0) {
            return 0L;
        }
        int shift = Math.min(Math.max(retryIndex, 0), 20);
        long delay = baseBackoffMs * (1L << shift);
        if (delay <= 0) {
            return MAX_BACKOFF_MS;
        }
        return Math.min(delay, MAX_BACKOFF_MS);
    }

    public void sleep(long millis) throws InterruptedException {
        if (millis > 0) {
            sleeper.sleep(millis);
        }
    }
}
