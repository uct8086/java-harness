package uct8086.ai.core.engine;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies {@link ModelRetryPolicy}: retryable vs non-retryable classification,
 * exponential backoff sequence, injected sleeper and cancellation gating.
 */
class ModelRetryPolicyTest {

    @Test
    void retriesRateLimitServerTimeoutAndConnectionErrors() {
        assertThat(ModelRetryPolicy.isRetryable(new RuntimeException("429 Too Many Requests"))).isTrue();
        assertThat(ModelRetryPolicy.isRetryable(new RuntimeException("503 Service Unavailable"))).isTrue();
        assertThat(ModelRetryPolicy.isRetryable(new RuntimeException("HTTP 502 Bad Gateway"))).isTrue();
        assertThat(ModelRetryPolicy.isRetryable(new RuntimeException("request timeout"))).isTrue();
        assertThat(ModelRetryPolicy.isRetryable(new SocketTimeoutException("read timed out"))).isTrue();
        assertThat(ModelRetryPolicy.isRetryable(new ConnectException("Connection refused"))).isTrue();
        assertThat(ModelRetryPolicy.isRetryable(new TimeoutException("timeout"))).isTrue();
        assertThat(ModelRetryPolicy.isRetryable(
                new RuntimeException("wrapped", new RuntimeException("connection reset by peer")))).isTrue();
    }

    @Test
    void doesNotRetryBusinessErrorsOrCancellation() {
        assertThat(ModelRetryPolicy.isRetryable(new RuntimeException("stream boom"))).isFalse();
        assertThat(ModelRetryPolicy.isRetryable(new RuntimeException("model down"))).isFalse();
        assertThat(ModelRetryPolicy.isRetryable(new IllegalArgumentException("bad request"))).isFalse();
        assertThat(ModelRetryPolicy.isRetryable(new CancellationException("cancelled"))).isFalse();
        assertThat(ModelRetryPolicy.isRetryable(new RuntimeException("429 too many requests",
                new CancellationException("cancelled")))).isFalse();
    }

    @Test
    void exponentialBackoffDoublesAndCaps() {
        ModelRetryPolicy policy = new ModelRetryPolicy(true, 5, 100);

        assertThat(policy.delayForAttempt(0)).isEqualTo(100);
        assertThat(policy.delayForAttempt(1)).isEqualTo(200);
        assertThat(policy.delayForAttempt(2)).isEqualTo(400);
        assertThat(policy.delayForAttempt(3)).isEqualTo(800);
        assertThat(policy.delayForAttempt(20)).isEqualTo(ModelRetryPolicy.MAX_DELAY_MS);
        assertThat(new ModelRetryPolicy(true, 5, 0).delayForAttempt(3)).isZero();
    }

    @Test
    void injectedSleeperRecordsBackoffDelaysWithoutWaiting() throws Exception {
        List<Long> slept = new ArrayList<>();
        ModelRetryPolicy policy = new ModelRetryPolicy(true, 3, 10, slept::add);

        policy.sleep(policy.delayForAttempt(0));
        policy.sleep(policy.delayForAttempt(1));
        policy.sleep(policy.delayForAttempt(2));

        assertThat(slept).containsExactly(10L, 20L, 40L);
    }

    @Test
    void canRetryHonorsEnabledAttemptLimitAndCancellation() {
        ModelRetryPolicy policy = new ModelRetryPolicy(true, 2, 10);
        RuntimeException retryable = new RuntimeException("429 Too Many Requests");

        assertThat(policy.canRetry(retryable, 0, false)).isTrue();
        assertThat(policy.canRetry(retryable, 1, false)).isTrue();
        assertThat(policy.canRetry(retryable, 2, false)).isFalse();
        assertThat(policy.canRetry(retryable, 0, true)).isFalse();
        assertThat(new ModelRetryPolicy(false, 3, 10).canRetry(retryable, 0, false)).isFalse();
        assertThat(new ModelRetryPolicy(true, 0, 10).canRetry(retryable, 0, false)).isFalse();
    }
}
