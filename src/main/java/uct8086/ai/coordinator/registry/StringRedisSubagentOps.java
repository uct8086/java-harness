package uct8086.ai.coordinator.registry;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * {@link SubagentRedisOps} backed by {@link StringRedisTemplate}.
 *
 * <p>Claim uses {@code SET lockKey token NX PX lockTtl} (atomic slot acquisition); state
 * transitions use Lua compare-by-token scripts so a late result/stop can never overwrite
 * STOPPED or a newer re-spawned generation under the same name.
 */
class StringRedisSubagentOps implements SubagentRedisOps {

    private static final String BIND_SCRIPT = """
            local raw = redis.call('GET', KEYS[1])
            if not raw then return 0 end
            local ok, cur = pcall(cjson.decode, raw)
            if not ok or type(cur) ~= 'table' then return 0 end
            if cur['token'] ~= ARGV[1] then return 0 end
            cur['sessionId'] = ARGV[2]
            cur['updatedAt'] = tonumber(ARGV[3])
            redis.call('SET', KEYS[1], cjson.encode(cur), 'PX', ARGV[4])
            return 1
            """;

    private static final String TRANSITION_SCRIPT = """
            local raw = redis.call('GET', KEYS[1])
            if not raw then return 0 end
            local ok, cur = pcall(cjson.decode, raw)
            if not ok or type(cur) ~= 'table' then return 0 end
            if cur['token'] ~= ARGV[1] then return 0 end
            if cur['status'] == 'STOPPED' then return 0 end
            if ARGV[2] ~= '' and cur['status'] ~= ARGV[2] then return 0 end
            cur['status'] = ARGV[3]
            cur['lastResponse'] = ARGV[4]
            cur['updatedAt'] = tonumber(ARGV[5])
            redis.call('SET', KEYS[1], cjson.encode(cur), 'PX', ARGV[6])
            redis.call('DEL', KEYS[2])
            return 1
            """;

    private static final String STOP_SCRIPT = """
            local raw = redis.call('GET', KEYS[1])
            if not raw then return 0 end
            local ok, cur = pcall(cjson.decode, raw)
            if not ok or type(cur) ~= 'table' then return 0 end
            if cur['token'] ~= ARGV[1] then return 0 end
            if cur['status'] ~= 'RUNNING' then return 0 end
            cur['status'] = 'STOPPED'
            cur['updatedAt'] = tonumber(ARGV[2])
            redis.call('SET', KEYS[1], cjson.encode(cur), 'PX', ARGV[3])
            redis.call('DEL', KEYS[2])
            return 1
            """;

    private static final String RENEW_SCRIPT = """
            local raw = redis.call('GET', KEYS[1])
            if not raw then return 0 end
            local ok, cur = pcall(cjson.decode, raw)
            if not ok or type(cur) ~= 'table' then return 0 end
            if cur['token'] ~= ARGV[1] or cur['status'] ~= 'RUNNING' then return 0 end
            cur['updatedAt'] = tonumber(ARGV[2])
            redis.call('SET', KEYS[1], cjson.encode(cur), 'PX', ARGV[3])
            redis.call('PEXPIRE', KEYS[2], ARGV[4])
            return 1
            """;

    private static final DefaultRedisScript<Long> BIND = script(BIND_SCRIPT);
    private static final DefaultRedisScript<Long> TRANSITION = script(TRANSITION_SCRIPT);
    private static final DefaultRedisScript<Long> STOP = script(STOP_SCRIPT);
    private static final DefaultRedisScript<Long> RENEW = script(RENEW_SCRIPT);

    private final StringRedisTemplate redisTemplate;

    StringRedisSubagentOps(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    private static DefaultRedisScript<Long> script(String text) {
        return new DefaultRedisScript<>(text, Long.class);
    }

    @Override
    public boolean setIfAbsent(String key, String value, Duration ttl) {
        return Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(key, value, ttl));
    }

    @Override
    public void set(String key, String value, Duration ttl) {
        redisTemplate.opsForValue().set(key, value, ttl);
    }

    @Override
    public String get(String key) {
        return redisTemplate.opsForValue().get(key);
    }

    @Override
    public boolean delete(String key) {
        return Boolean.TRUE.equals(redisTemplate.delete(key));
    }

    @Override
    public boolean bindSession(String key, String token, String sessionId,
                               long updatedAtMillis, Duration ttl) {
        Long result = redisTemplate.execute(BIND, List.of(key), token, sessionId,
                String.valueOf(updatedAtMillis), String.valueOf(ttl.toMillis()));
        return result != null && result > 0;
    }

    @Override
    public boolean transition(String key, String lockKey, String token, String expectedStatus,
                              String newStatus, String response, long updatedAtMillis,
                              Duration ttl) {
        Long result = redisTemplate.execute(TRANSITION, List.of(key, lockKey), token,
                expectedStatus == null ? "" : expectedStatus, newStatus,
                response == null ? "" : response, String.valueOf(updatedAtMillis),
                String.valueOf(ttl.toMillis()));
        return result != null && result > 0;
    }

    @Override
    public boolean stopIfRunning(String key, String lockKey, String token,
                                 long updatedAtMillis, Duration ttl) {
        Long result = redisTemplate.execute(STOP, List.of(key, lockKey), token,
                String.valueOf(updatedAtMillis), String.valueOf(ttl.toMillis()));
        return result != null && result > 0;
    }

    @Override
    public boolean renewIfRunning(String key, String lockKey, String token,
                                  long updatedAtMillis, Duration stateTtl, Duration lockTtl) {
        Long result = redisTemplate.execute(RENEW, List.of(key, lockKey), token,
                String.valueOf(updatedAtMillis), String.valueOf(stateTtl.toMillis()),
                String.valueOf(lockTtl.toMillis()));
        return result != null && result > 0;
    }

    @Override
    public void indexAdd(String indexKey, String name, Duration ttl) {
        redisTemplate.opsForSet().add(indexKey, name);
        redisTemplate.expire(indexKey, ttl);
    }

    @Override
    public Set<String> indexMembers(String indexKey) {
        Set<String> members = redisTemplate.opsForSet().members(indexKey);
        return members == null ? Set.of() : members;
    }
}
