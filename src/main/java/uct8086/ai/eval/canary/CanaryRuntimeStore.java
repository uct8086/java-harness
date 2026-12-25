package uct8086.ai.eval.canary;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared canary runtime state (P2 phase A): stores the current canary run
 * (runId/startedAt/trigger/owner instance/status) in Redis
 * ({@code harness:eval:canary:current}) with a TTL so multiple backend replicas report
 * a consistent {@code /api/eval/canary/status}. Release/renew are Lua
 * compare-by-owner-token operations so an old monitor can never clear another
 * instance's state.
 *
 * <p>When Redis is unavailable (or no template is configured) every operation degrades
 * to an in-memory entry with the same owner/TTL semantics and logs a WARN once per
 * failure path. Single-instance behaviour keeps working; multi-replica status sharing
 * is disabled while Redis is down.
 */
@Component
public class CanaryRuntimeStore {

    private static final Logger log = LoggerFactory.getLogger(CanaryRuntimeStore.class);

    public static final String CURRENT_KEY = "harness:eval:canary:current";

    private static final String CLEAR_SCRIPT = """
            local raw = redis.call('GET', KEYS[1])
            if not raw then return 0 end
            local ok, state = pcall(cjson.decode, raw)
            if ok and type(state) == 'table' and state['owner'] == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """;

    private static final String RENEW_SCRIPT = """
            local raw = redis.call('GET', KEYS[1])
            if not raw then return 0 end
            local ok, state = pcall(cjson.decode, raw)
            if ok and type(state) == 'table' and state['owner'] == ARGV[1] then
              redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
              return 1
            end
            return 0
            """;

    private static final DefaultRedisScript<Long> CLEAR =
            new DefaultRedisScript<>(CLEAR_SCRIPT, Long.class);
    private static final DefaultRedisScript<Long> RENEW =
            new DefaultRedisScript<>(RENEW_SCRIPT, Long.class);
    private static final long DEFAULT_TTL_MS = 60_000L;

    private record MemoryEntry(CanaryRuntimeState state, long expiresAtMillis) {
        boolean expired(long now) {
            return expiresAtMillis <= now;
        }
    }

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Map<String, MemoryEntry> memoryFallback = new ConcurrentHashMap<>();

    @Autowired
    public CanaryRuntimeStore(ObjectProvider<StringRedisTemplate> redisTemplateProvider,
                              ObjectMapper objectMapper) {
        this(redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null,
                objectMapper);
    }

    /** Test-friendly constructor; pass {@code null} to force memory fallback. */
    public CanaryRuntimeStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    /** Store/replace the current state with a TTL (best-effort Redis, memory fallback). */
    public void set(CanaryRuntimeState state, Duration ttl) {
        if (state == null) {
            return;
        }
        long ttlMs = normalizeTtlMs(ttl);
        String json = writeJson(state);
        if (redisTemplate != null) {
            try {
                redisTemplate.opsForValue().set(CURRENT_KEY, json, Duration.ofMillis(ttlMs));
                memoryFallback.remove(CURRENT_KEY);
                return;
            } catch (Exception e) {
                log.warn("[EVAL-CANARY] Redis runtime state set failed key={}: {}; "
                        + "falling back to in-memory state (multi-replica status sharing disabled)",
                        CURRENT_KEY, e.getMessage());
            }
        }
        memoryFallback.put(CURRENT_KEY, new MemoryEntry(state, System.currentTimeMillis() + ttlMs));
    }

    /** Refresh the TTL of the state only when the caller still owns it. */
    public boolean renew(CanaryRuntimeState state, Duration ttl) {
        if (state == null || state.owner() == null) {
            return false;
        }
        long ttlMs = normalizeTtlMs(ttl);
        String json = writeJson(state);
        if (redisTemplate != null) {
            try {
                Long result = redisTemplate.execute(RENEW, List.of(CURRENT_KEY), state.owner(),
                        json, String.valueOf(ttlMs));
                if (result == null) {
                    log.warn("[EVAL-CANARY] Redis runtime state renew returned null key={}; "
                            + "using in-memory fallback", CURRENT_KEY);
                } else if (result > 0) {
                    memoryFallback.remove(CURRENT_KEY);
                    return true;
                } else {
                    return false;
                }
            } catch (Exception e) {
                log.warn("[EVAL-CANARY] Redis runtime state renew failed key={}: {}; "
                        + "using in-memory fallback", CURRENT_KEY, e.getMessage());
            }
        }
        MemoryEntry current = memoryFallback.get(CURRENT_KEY);
        long now = System.currentTimeMillis();
        if (current == null || current.expired(now)
                || current.state().owner() == null
                || !current.state().owner().equals(state.owner())) {
            return false;
        }
        memoryFallback.put(CURRENT_KEY, new MemoryEntry(state, now + ttlMs));
        return true;
    }

    /**
     * Conditionally clear the state only if the stored owner token matches. Always
     * clears a matching in-memory fallback entry too so a Redis recovery cannot leave
     * a stale local entry behind.
     */
    public boolean clear(String ownerToken) {
        if (ownerToken == null || ownerToken.isBlank()) {
            return false;
        }
        boolean cleared = false;
        if (redisTemplate != null) {
            try {
                Long result = redisTemplate.execute(CLEAR, List.of(CURRENT_KEY), ownerToken);
                cleared = result != null && result > 0;
            } catch (Exception e) {
                log.warn("[EVAL-CANARY] Redis runtime state clear failed key={}: {}; "
                        + "clearing in-memory fallback", CURRENT_KEY, e.getMessage());
            }
        }
        boolean[] memoryCleared = {false};
        memoryFallback.computeIfPresent(CURRENT_KEY, (k, current) -> {
            if (current.state().owner() != null
                    && current.state().owner().equals(ownerToken)) {
                memoryCleared[0] = true;
                return null;
            }
            return current;
        });
        return cleared || memoryCleared[0];
    }

    /** Read the current shared state (Redis first, memory fallback when Redis fails). */
    public Optional<CanaryRuntimeState> read() {
        if (redisTemplate != null) {
            try {
                String raw = redisTemplate.opsForValue().get(CURRENT_KEY);
                if (raw == null || raw.isBlank()) {
                    return Optional.empty();
                }
                return Optional.ofNullable(objectMapper.readValue(raw, CanaryRuntimeState.class));
            } catch (Exception e) {
                log.warn("[EVAL-CANARY] Redis runtime state read failed key={}: {}; "
                        + "falling back to in-memory state", CURRENT_KEY, e.getMessage());
            }
        }
        MemoryEntry current = memoryFallback.get(CURRENT_KEY);
        if (current == null) {
            return Optional.empty();
        }
        if (current.expired(System.currentTimeMillis())) {
            memoryFallback.remove(CURRENT_KEY, current);
            return Optional.empty();
        }
        return Optional.of(current.state());
    }

    private long normalizeTtlMs(Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            return DEFAULT_TTL_MS;
        }
        long ms = ttl.toMillis();
        return ms <= 0 ? 1L : ms;
    }

    private String writeJson(CanaryRuntimeState state) {
        try {
            return objectMapper.writeValueAsString(state);
        } catch (Exception e) {
            throw new IllegalStateException("failed to serialize canary runtime state: "
                    + e.getMessage(), e);
        }
    }
}
