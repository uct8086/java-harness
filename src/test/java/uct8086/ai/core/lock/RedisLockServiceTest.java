package uct8086.ai.core.lock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

class RedisLockServiceTest {

    @Test
    void memoryFallbackAcquiresRejectsAndOnlyOwnerCanRelease() {
        RedisLockService service = new RedisLockService((StringRedisTemplate) null);
        RedisLockService.LockHandle first = service.tryLock("k1", Duration.ofSeconds(30));
        assertThat(first).isNotNull();
        assertThat(first.redisBacked()).isFalse();

        assertThat(service.tryLock("k1", Duration.ofSeconds(30))).isNull();
        assertThat(service.isLocked("k1")).isTrue();

        RedisLockService.LockHandle impostor = new RedisLockService.LockHandle(
                "k1", "other-token", false, System.currentTimeMillis() + 1000, 1000);
        assertThat(service.unlock(impostor)).isFalse();
        assertThat(service.isLocked("k1")).isTrue();

        assertThat(service.unlock(first)).isTrue();
        assertThat(service.isLocked("k1")).isFalse();
        assertThat(service.unlock(first)).isFalse();
    }

    @Test
    void memoryFallbackRenewRequiresOwnerAndExpiredLocksAreReusable() throws Exception {
        RedisLockService service = new RedisLockService((StringRedisTemplate) null);
        RedisLockService.LockHandle handle = service.tryLock("k2", Duration.ofMillis(200));
        assertThat(handle).isNotNull();
        assertThat(service.renew(handle)).isTrue();
        RedisLockService.LockHandle impostor = new RedisLockService.LockHandle(
                "k2", "other", false, System.currentTimeMillis() + 100, 100);
        assertThat(service.renew(impostor)).isFalse();

        RedisLockService shortLived = new RedisLockService((StringRedisTemplate) null);
        RedisLockService.LockHandle expiring = shortLived.tryLock("k3", Duration.ofMillis(5));
        assertThat(expiring).isNotNull();
        Thread.sleep(30);
        RedisLockService.LockHandle reacquired = shortLived.tryLock("k3", Duration.ofSeconds(1));
        assertThat(reacquired).isNotNull();
        assertThat(shortLived.unlock(expiring)).isFalse();
        assertThat(shortLived.unlock(reacquired)).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisPathUsesSetNxAndOwnerTokenLuaUnlock() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(eq("lock:key"), anyString(), any(Duration.class)))
                .thenReturn(true, false);
        when(redis.execute(any(RedisScript.class), anyList(), any()))
                .thenReturn(1L, 0L);
        RedisLockService service = new RedisLockService(redis);

        RedisLockService.LockHandle handle = service.tryLock("lock:key", Duration.ofSeconds(10));
        assertThat(handle).isNotNull();
        assertThat(handle.redisBacked()).isTrue();
        assertThat(handle.token()).isNotBlank();

        // Another contender is rejected by Redis (SET NX returned false) without falling
        // back to a local lock.
        assertThat(service.tryLock("lock:key", Duration.ofSeconds(10))).isNull();
        assertThat(service.tryLock("lock:key", Duration.ofSeconds(10))).isNull();

        assertThat(service.unlock(handle)).isTrue();
        ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Object> token = ArgumentCaptor.forClass(Object.class);
        verify(redis).execute(any(RedisScript.class), keys.capture(), token.capture());
        assertThat(keys.getValue()).containsExactly("lock:key");
        assertThat(token.getValue()).isEqualTo(handle.token());

        // Lua returns 0 when the token does not match (not owner) -> unlock false.
        RedisLockService.LockHandle stale = new RedisLockService.LockHandle(
                "lock:key", "stale-token", true, 0, 10_000);
        assertThat(service.unlock(stale)).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisFailureFallsBackToMemoryLockAndIsLockedFallsBack() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RuntimeException("redis down"));
        when(redis.hasKey(anyString())).thenThrow(new RuntimeException("redis down"));
        RedisLockService service = new RedisLockService(redis);

        RedisLockService.LockHandle handle = service.tryLock("lock:down", Duration.ofSeconds(5));
        assertThat(handle).isNotNull();
        assertThat(handle.redisBacked()).isFalse();
        assertThat(service.tryLock("lock:down", Duration.ofSeconds(5))).isNull();
        assertThat(service.isLocked("lock:down")).isTrue();
        assertThat(service.unlock(handle)).isTrue();
        assertThat(service.isLocked("lock:down")).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisRenewUsesOwnerTokenAndReportsLostOwnership() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any()))
                .thenReturn(1L, 0L);
        when(redis.hasKey("lock:renew")).thenReturn(true);
        RedisLockService service = new RedisLockService(redis);

        RedisLockService.LockHandle handle = service.tryLock("lock:renew", Duration.ofSeconds(5));
        assertThat(handle).isNotNull();
        assertThat(service.renew(handle)).isTrue();
        assertThat(service.renew(handle)).isFalse();
        assertThat(service.isLocked("lock:renew")).isTrue();
    }
}
