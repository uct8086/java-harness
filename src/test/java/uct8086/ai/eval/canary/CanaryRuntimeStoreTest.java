package uct8086.ai.eval.canary;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import uct8086.ai.eval.EvalTestSupport;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P2-A: shared canary runtime store (Redis + owner-safe clear + memory fallback). */
class CanaryRuntimeStoreTest {

    private final ObjectMapper mapper = EvalTestSupport.mapper();
    private final Instant startedAt = Instant.parse("2026-01-02T03:04:05Z");

    private CanaryRuntimeState state(String owner) {
        return new CanaryRuntimeState("run-1", startedAt, "MANUAL", owner, "instance-1", "RUNNING");
    }

    @Test
    void memoryFallbackStoresRenewsAndClearsOnlyMatchingOwner() {
        CanaryRuntimeStore store = new CanaryRuntimeStore((StringRedisTemplate) null, mapper);
        CanaryRuntimeState state = state("owner-1");
        store.set(state, Duration.ofSeconds(30));

        assertThat(store.read()).contains(state);
        assertThat(store.renew(state, Duration.ofSeconds(30))).isTrue();
        assertThat(store.clear("other-owner")).isFalse();
        assertThat(store.read()).contains(state);
        assertThat(store.clear("owner-1")).isTrue();
        assertThat(store.read()).isEmpty();
        assertThat(store.clear("owner-1")).isFalse();
    }

    @Test
    void redisPathUsesSharedKeyValueAndScripts() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        String json = mapper.writeValueAsString(state("owner-1"));
        when(valueOps.get(CanaryRuntimeStore.CURRENT_KEY)).thenReturn(json);
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                any(List.class), any(Object.class))).thenReturn(1L);

        CanaryRuntimeStore store = new CanaryRuntimeStore(redis, mapper);
        CanaryRuntimeState state = state("owner-1");
        store.set(state, Duration.ofSeconds(45));
        verify(valueOps).set(CanaryRuntimeStore.CURRENT_KEY, json, Duration.ofSeconds(45));

        assertThat(store.read()).contains(state);
        assertThat(store.clear("owner-1")).isTrue();
    }

    @Test
    void redisFailureFallsBackToMemoryForSetReadRenewAndClear() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenThrow(new IllegalStateException("redis down"));
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                any(List.class), any(Object.class)))
                .thenThrow(new IllegalStateException("redis down"));

        CanaryRuntimeStore store = new CanaryRuntimeStore(redis, mapper);
        CanaryRuntimeState state = state("owner-fallback");
        store.set(state, Duration.ofSeconds(30));
        assertThat(store.read()).contains(state);
        assertThat(store.renew(state, Duration.ofSeconds(30))).isTrue();
        assertThat(store.clear("owner-fallback")).isTrue();
        assertThat(store.read()).isEmpty();
    }

    @Test
    void redisUnavailableForReadFallsBackToLocalState() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenThrow(new IllegalStateException("down"));

        CanaryRuntimeStore store = new CanaryRuntimeStore(redis, mapper);
        CanaryRuntimeState state = state("owner-2");
        store.set(state, Duration.ofSeconds(30));
        assertThat(store.read()).contains(state);
        assertThat(store.renew(state, Duration.ofSeconds(30))).isTrue();
    }
}
