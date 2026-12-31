package uct8086.ai.coordinator.registry;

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
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

class StringRedisSubagentOpsTest {

    @Test
    @SuppressWarnings("unchecked")
    void basicOperationsDelegateToRedisTemplate() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        SetOperations<String, String> sets = mock(SetOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.opsForSet()).thenReturn(sets);
        when(values.setIfAbsent(eq("lock:7:worker"), eq("tok"), any(Duration.class)))
                .thenReturn(true);
        when(values.get("state")).thenReturn("json");
        when(redis.delete("lock")).thenReturn(true);
        when(sets.members("index")).thenReturn(Set.of("a", "b"));
        StringRedisSubagentOps ops = new StringRedisSubagentOps(redis);

        assertThat(ops.setIfAbsent("lock:7:worker", "tok", Duration.ofSeconds(5))).isTrue();
        ops.set("state", "json2", Duration.ofSeconds(5));
        assertThat(ops.get("state")).isEqualTo("json");
        assertThat(ops.delete("lock")).isTrue();
        ops.indexAdd("index", "a", Duration.ofSeconds(10));
        assertThat(ops.indexMembers("index")).containsExactlyInAnyOrder("a", "b");
        verify(values).set("state", "json2", Duration.ofSeconds(5));
        verify(sets).add("index", "a");
        verify(redis).expire(eq("index"), any(Duration.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void luaScriptMethodsPassExpectedKeysAndArguments() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(1L);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any(),
                any())).thenReturn(1L);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any()))
                .thenReturn(1L);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any()))
                .thenReturn(1L);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any(),
                any(), any())).thenReturn(null);
        StringRedisSubagentOps ops = new StringRedisSubagentOps(redis);
        Duration ttl = Duration.ofSeconds(10);

        assertThat(ops.bindSession("state", "tok", "sess", 100L, ttl)).isTrue();
        assertThat(ops.transition("state", "lock", "tok", "", "COMPLETED", "ok", 200L, ttl))
                .isTrue();
        assertThat(ops.stopIfRunning("state", "lock", "tok", 300L, ttl)).isTrue();
        assertThat(ops.renewIfRunning("state", "lock", "tok", 400L, ttl, ttl)).isTrue();

        verify(redis).execute(any(RedisScript.class), eq(List.of("state")), eq("tok"),
                eq("sess"), eq("100"), eq("10000"));
        verify(redis).execute(any(RedisScript.class), eq(List.of("state", "lock")), eq("tok"),
                eq(""), eq("COMPLETED"), eq("ok"), eq("200"), eq("10000"));
        verify(redis).execute(any(RedisScript.class), eq(List.of("state", "lock")), eq("tok"),
                eq("300"), eq("10000"));
        verify(redis).execute(any(RedisScript.class), eq(List.of("state", "lock")), eq("tok"),
                eq("400"), eq("10000"), eq("10000"));
    }
}
