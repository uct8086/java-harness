package uct8086.ai.coordinator.registry;

import java.time.Duration;
import java.util.Set;

/**
 * Thin Redis operation boundary used by {@link RedisSubagentRegistry}. Production uses
 * {@link StringRedisSubagentOps} (StringRedisTemplate + Lua scripts); tests can inject
 * an in-memory fake implementing the exact token/status semantics.
 */
interface SubagentRedisOps {

    boolean setIfAbsent(String key, String value, Duration ttl);

    void set(String key, String value, Duration ttl);

    String get(String key);

    boolean delete(String key);

    /** Update sessionId only when the stored token matches. */
    boolean bindSession(String key, String token, String sessionId, long updatedAtMillis,
                        Duration ttl);

    /**
     * Atomically set {@code newStatus}/{@code response} when the stored token matches,
     * the current status is not STOPPED and (when non-blank) equals
     * {@code expectedStatus}; releases {@code lockKey} and refreshes {@code ttl}.
     */
    boolean transition(String key, String lockKey, String token, String expectedStatus,
                       String newStatus, String response, long updatedAtMillis, Duration ttl);

    /** Atomically mark STOPPED when token matches and current status is RUNNING. */
    boolean stopIfRunning(String key, String lockKey, String token, long updatedAtMillis,
                          Duration ttl);

    /** Renew state/lock TTLs while token matches and status is RUNNING. */
    boolean renewIfRunning(String key, String lockKey, String token, long updatedAtMillis,
                           Duration stateTtl, Duration lockTtl);

    void indexAdd(String indexKey, String name, Duration ttl);

    Set<String> indexMembers(String indexKey);
}
