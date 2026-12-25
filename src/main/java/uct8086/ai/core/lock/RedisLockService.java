package uct8086.ai.core.lock;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Small distributed mutual-exclusion lock service.
 *
 * <p>Redis path: {@code SET key ownerToken NX PX ttl}; safe release and renew via Lua
 * compare-by-owner-token scripts so only the lock owner can unlock/renew it. TTL bounds
 * lock lifetime if a holder crashes; callers should choose a TTL covering the guarded
 * operation plus a margin and may call {@link #renew(LockHandle)} periodically.
 *
 * <p>Degradation (auto): if Redis throws (unavailable), a warning is logged and the
 * operation falls back to an in-process lock map with the same owner-token/TTL semantics.
 * That keeps single-instance behaviour working, but during the outage two instances can
 * both hold the same lock key (local maps are per JVM) — multi-replica safety is
 * documented as disabled while Redis is down.
 */
@Component
public class RedisLockService {

    private static final Logger log = LoggerFactory.getLogger(RedisLockService.class);

    private static final String UNLOCK_SCRIPT = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            else
              return 0
            end
            """;

    private static final String RENEW_SCRIPT = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            else
              return 0
            end
            """;

    private static final DefaultRedisScript<Long> UNLOCK =
            new DefaultRedisScript<>(UNLOCK_SCRIPT, Long.class);
    private static final DefaultRedisScript<Long> RENEW =
            new DefaultRedisScript<>(RENEW_SCRIPT, Long.class);
    private static final long DEFAULT_TTL_MS = 60_000L;

    private final StringRedisTemplate redisTemplate;
    private final String instanceId = UUID.randomUUID().toString();
    private final Map<String, LocalLock> localLocks = new ConcurrentHashMap<>();

    @Autowired
    public RedisLockService(ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this(redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null);
    }

    /** Test-friendly constructor; pass {@code null} to force the in-memory fallback. */
    public RedisLockService(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /** Handle for an acquired lock; must be passed back to unlock/renew. */
    public record LockHandle(String key, String token, boolean redisBacked,
                             long expiresAtMillis, long ttlMillis) {
    }

    private static final class LocalLock {
        final String token;
        volatile long expiresAt;

        LocalLock(String token, long expiresAt) {
            this.token = token;
            this.expiresAt = expiresAt;
        }
    }

    /**
     * Try to acquire {@code key} for {@code ttl}.
     *
     * @return the lock handle when acquired, or {@code null} when it is already held
     */
    public LockHandle tryLock(String key, Duration ttl) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("lock key is required");
        }
        long ttlMs = ttl == null || ttl.isZero() || ttl.isNegative() ? DEFAULT_TTL_MS : ttl.toMillis();
        if (ttlMs <= 0) {
            ttlMs = DEFAULT_TTL_MS;
        }
        String token = instanceId + ":" + UUID.randomUUID();
        long now = System.currentTimeMillis();
        if (redisTemplate != null) {
            try {
                Boolean acquired = redisTemplate.opsForValue()
                        .setIfAbsent(key, token, Duration.ofMillis(ttlMs));
                if (Boolean.TRUE.equals(acquired)) {
                    return new LockHandle(key, token, true, now + ttlMs, ttlMs);
                }
                if (Boolean.FALSE.equals(acquired)) {
                    return null;
                }
                // null is not a successful acquisition; treat as contention.
                return null;
            } catch (Exception e) {
                log.warn("[LOCK] Redis acquire failed key={}: {}; falling back to in-memory "
                        + "lock (multi-replica safety disabled while Redis is unavailable)",
                        key, e.getMessage());
            }
        }
        LocalLock fresh = new LocalLock(token, now + ttlMs);
        LocalLock result = localLocks.compute(key, (k, current) -> {
            if (current != null && current.expiresAt > now) {
                return current;
            }
            return fresh;
        });
        if (result == fresh) {
            return new LockHandle(key, token, false, now + ttlMs, ttlMs);
        }
        return null;
    }

    /**
     * Release the lock only when the caller still owns it (owner token matches).
     *
     * @return true if this call removed the lock, false if it was not owned/expired
     */
    public boolean unlock(LockHandle handle) {
        if (handle == null) {
            return false;
        }
        if (handle.redisBacked()) {
            if (redisTemplate == null) {
                return false;
            }
            try {
                Long result = redisTemplate.execute(UNLOCK, List.of(handle.key()), handle.token());
                return result != null && result > 0;
            } catch (Exception e) {
                log.warn("[LOCK] Redis unlock failed key={}: {}", handle.key(), e.getMessage());
                return false;
            }
        }
        boolean[] removed = {false};
        localLocks.computeIfPresent(handle.key(), (k, current) -> {
            if (current.token.equals(handle.token())) {
                removed[0] = true;
                return null;
            }
            return current;
        });
        return removed[0];
    }

    /**
     * Refresh the TTL of an owned lock (best-effort; returns false when ownership was
     * lost, the lock expired, or Redis failed).
     */
    public boolean renew(LockHandle handle) {
        if (handle == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (handle.redisBacked()) {
            if (redisTemplate == null) {
                return false;
            }
            try {
                Long result = redisTemplate.execute(RENEW, List.of(handle.key()), handle.token(),
                        String.valueOf(handle.ttlMillis()));
                return result != null && result > 0;
            } catch (Exception e) {
                log.warn("[LOCK] Redis renew failed key={}: {}", handle.key(), e.getMessage());
                return false;
            }
        }
        boolean[] renewed = {false};
        localLocks.computeIfPresent(handle.key(), (k, current) -> {
            if (current.token.equals(handle.token()) && current.expiresAt > now) {
                current.expiresAt = now + handle.ttlMillis();
                renewed[0] = true;
                return current;
            }
            return current;
        });
        return renewed[0];
    }

    /** Best-effort check whether a lock key is currently held (Redis, falling back local). */
    public boolean isLocked(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        if (redisTemplate != null) {
            try {
                return Boolean.TRUE.equals(redisTemplate.hasKey(key));
            } catch (Exception e) {
                log.warn("[LOCK] Redis isLocked failed key={}: {}; checking local fallback",
                        key, e.getMessage());
            }
        }
        LocalLock current = localLocks.get(key);
        return current != null && current.expiresAt > System.currentTimeMillis();
    }
}
