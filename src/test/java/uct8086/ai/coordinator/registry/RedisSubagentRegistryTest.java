package uct8086.ai.coordinator.registry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import uct8086.ai.core.config.HarnessProperties;

class RedisSubagentRegistryTest {

    private static RedisSubagentRegistry registry(FakeOps ops, HarnessProperties props) {
        return new RedisSubagentRegistry(ops, new ObjectMapper(), props);
    }

    @Test
    void reserveUsesRedisKeysRejectsDuplicateAndAllowsReuseAfterTerminal() {
        FakeOps ops = new FakeOps();
        HarnessProperties props = new HarnessProperties();
        RedisSubagentRegistry registry = registry(ops, props);
        try {
            SubagentRegistry.SubagentState state = registry.reserve(7L, "researcher", "role",
                    "task-1", 2, "main");

            assertThat(registry.backendMode()).isEqualTo("redis");
            assertThat(ops.values).containsKey("harness:subagent:7:researcher");
            assertThat(ops.locks).containsKey("harness:subagent:lock:7:researcher");
            assertThat(ops.index("harness:subagent:index:7")).containsExactly("researcher");
            assertThat(ops.values.get("harness:subagent:7:researcher"))
                    .contains("\"role\":\"role\"")
                    .contains("\"task\":\"task-1\"")
                    .contains("\"status\":\"RUNNING\"")
                    .contains("\"depth\":2")
                    .contains("\"parentName\":\"main\"")
                    .contains(state.token());

            assertThatThrownBy(() -> registry.reserve(7L, "researcher", "role",
                    "task-2", 1, "main"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already running");

            registry.bindSession(state, "sub-1");
            assertThat(registry.get(7L, "researcher")).get()
                    .extracting(SubagentRegistry.SubagentState::sessionId).isEqualTo("sub-1");
            assertThat(ops.values.get("harness:subagent:7:researcher")).contains("sub-1");

            assertThat(registry.markCompleted(state, "done")).isTrue();
            assertThat(ops.locks).doesNotContainKey("harness:subagent:lock:7:researcher");
            assertThat(registry.get(7L, "researcher")).get()
                    .extracting(SubagentRegistry.SubagentState::status)
                    .isEqualTo(SubagentRegistry.Status.COMPLETED);
            assertThat(registry.list(7L)).hasSize(1);

            // Re-spawn under the same name succeeds; an old generation's late result is
            // rejected by the compare-by-token transition.
            SubagentRegistry.SubagentState again = registry.reserve(7L, "researcher", "role2",
                    "task-2", 1, "main");
            assertThat(again.token()).isNotEqualTo(state.token());
            assertThat(ops.locks).containsKey("harness:subagent:lock:7:researcher");
            assertThat(registry.markCompleted(state, "late")).isFalse();
            assertThat(registry.markFailed(state, "late fail")).isFalse();
            registry.markStopped(state);
            assertThat(registry.get(7L, "researcher")).get()
                    .extracting(SubagentRegistry.SubagentState::status)
                    .isEqualTo(SubagentRegistry.Status.RUNNING);
            assertThat(registry.get(7L, "researcher").get().role()).isEqualTo("role2");
        } finally {
            registry.close();
        }
    }

    @Test
    void stopCancelsFutureAndLateResultCannotOverwriteStopped() {
        FakeOps ops = new FakeOps();
        RedisSubagentRegistry registry = registry(ops, new HarnessProperties());
        try {
            SubagentRegistry.SubagentState state = registry.reserve(7L, "worker", "role",
                    "task", 1, "main");
            registry.bindSession(state, "s-1");
            SubagentRegistryTest.FakeFuture future = new SubagentRegistryTest.FakeFuture();
            registry.attachFuture(state, future);

            registry.markStopped(state);

            assertThat(state.status()).isEqualTo(SubagentRegistry.Status.STOPPED);
            assertThat(future.cancelled.get()).isTrue();
            assertThat(ops.locks).doesNotContainKey("harness:subagent:lock:7:worker");
            assertThat(registry.markCompleted(state, "late")).isFalse();
            assertThat(registry.markFailed(state, "late error")).isFalse();
            assertThat(registry.get(7L, "worker")).get()
                    .extracting(SubagentRegistry.SubagentState::status)
                    .isEqualTo(SubagentRegistry.Status.STOPPED);
            assertThat(registry.get(7L, "worker").get().lastResponse()).isNull();
        } finally {
            registry.close();
        }
    }

    @Test
    void heartbeatRenewsOwnedRunningState() {
        FakeOps ops = new FakeOps();
        RedisSubagentRegistry registry = registry(ops, new HarnessProperties());
        try {
            SubagentRegistry.SubagentState state = registry.reserve(7L, "worker", "role",
                    "task", 1, "main");
            long before = ops.renewCount.get();
            ReflectionTestUtils.invokeMethod(registry, "heartbeatOnce");
            assertThat(ops.renewCount.get()).isEqualTo(before + 1);
            assertThat(registry.get(7L, "worker")).get()
                    .extracting(SubagentRegistry.SubagentState::status)
                    .isEqualTo(SubagentRegistry.Status.RUNNING);
            assertThat(state.status()).isEqualTo(SubagentRegistry.Status.RUNNING);
        } finally {
            registry.close();
        }
    }

    @Test
    void heartbeatCancelsLocalRunWhenOwnershipLost() {
        FakeOps ops = new FakeOps();
        RedisSubagentRegistry registry = registry(ops, new HarnessProperties());
        try {
            SubagentRegistry.SubagentState state = registry.reserve(7L, "worker", "role",
                    "task", 1, "main");
            SubagentRegistryTest.FakeFuture future = new SubagentRegistryTest.FakeFuture();
            registry.attachFuture(state, future);
            // Simulate another instance stopping the shared state.
            boolean stopped = ops.stopIfRunning("harness:subagent:7:worker",
                    "harness:subagent:lock:7:worker", state.token(),
                    System.currentTimeMillis(), Duration.ofHours(1));
            assertThat(stopped).isTrue();

            ReflectionTestUtils.invokeMethod(registry, "heartbeatOnce");

            assertThat(future.cancelled.get()).isTrue();
            assertThat(registry.get(7L, "worker")).get()
                    .extracting(SubagentRegistry.SubagentState::status)
                    .isEqualTo(SubagentRegistry.Status.STOPPED);
        } finally {
            registry.close();
        }
    }

    @Test
    void redisFailureDegradesSafelyToInMemoryFallback() {
        FakeOps ops = new FakeOps();
        ops.down = true;
        RedisSubagentRegistry registry = registry(ops, new HarnessProperties());
        try {
            SubagentRegistry.SubagentState state = registry.reserve(7L, "worker", "role",
                    "task", 1, "main");
            assertThat(state.status()).isEqualTo(SubagentRegistry.Status.RUNNING);
            assertThatThrownBy(() -> registry.reserve(7L, "worker", "role", "task2", 1, "main"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already running");

            registry.bindSession(state, "s-1");
            assertThat(registry.get(7L, "worker")).get()
                    .extracting(SubagentRegistry.SubagentState::sessionId).isEqualTo("s-1");
            assertThat(registry.markCompleted(state, "done")).isTrue();
            assertThat(registry.get(7L, "worker")).get()
                    .extracting(SubagentRegistry.SubagentState::status)
                    .isEqualTo(SubagentRegistry.Status.COMPLETED);
            assertThat(registry.list(7L)).hasSize(1);

            // Once Redis recovers, the degraded terminal update is still preferred for
            // the same token instead of the stale Redis RUNNING state.
            ops.down = false;
            ops.values.put("harness:subagent:7:worker", registryJson("worker", "role",
                    "task", "s-1", "RUNNING", 1, "main", state.token()));
            assertThat(registry.get(7L, "worker")).get()
                    .extracting(SubagentRegistry.SubagentState::status)
                    .isEqualTo(SubagentRegistry.Status.COMPLETED);
        } finally {
            registry.close();
        }
    }

    @Test
    void getFallsBackWhenRedisGetFailsAndTransitionImportsIntoFallback() {
        FakeOps ops = new FakeOps();
        RedisSubagentRegistry registry = registry(ops, new HarnessProperties());
        try {
            SubagentRegistry.SubagentState state = registry.reserve(7L, "worker", "role",
                    "task", 1, "main");
            ops.failGet = true;
            // No degraded fallback write yet: get returns empty rather than throwing.
            assertThat(registry.get(7L, "worker")).isEqualTo(Optional.empty());

            // A Redis failure during transition imports the state into the fallback and
            // completes it there.
            ops.failGet = false;
            ops.down = true;
            assertThat(registry.markCompleted(state, "done")).isTrue();
            assertThat(registry.get(7L, "worker")).get()
                    .extracting(SubagentRegistry.SubagentState::status)
                    .isEqualTo(SubagentRegistry.Status.COMPLETED);
            assertThat(registry.list(7L)).hasSize(1);
        } finally {
            registry.close();
        }
    }

    private static String registryJson(String name, String role, String task, String sessionId,
                                       String status, int depth, String parent, String token) {
        try {
            return new ObjectMapper().writeValueAsString(new SubagentRecord(name, role, task,
                    sessionId, status, depth, parent, token, 1L, 1L, null));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** In-memory fake mirroring the Lua token/status transition semantics. */
    static final class FakeOps implements SubagentRedisOps {
        final Map<String, String> values = new HashMap<>();
        final Map<String, String> locks = new HashMap<>();
        final Map<String, Set<String>> sets = new HashMap<>();
        final AtomicInteger renewCount = new AtomicInteger();
        volatile boolean down;
        volatile boolean failGet;

        private final ObjectMapper mapper = new ObjectMapper();

        private void check(String op) {
            if (down) {
                throw new RuntimeException("redis down (" + op + ")");
            }
        }

        private SubagentRecord parse(String raw) {
            try {
                return mapper.readValue(raw, SubagentRecord.class);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        private String write(SubagentRecord rec) {
            try {
                return mapper.writeValueAsString(rec);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public boolean setIfAbsent(String key, String value, Duration ttl) {
            check("setIfAbsent");
            if (locks.containsKey(key)) {
                return false;
            }
            locks.put(key, value);
            return true;
        }

        @Override
        public void set(String key, String value, Duration ttl) {
            check("set");
            values.put(key, value);
        }

        @Override
        public String get(String key) {
            if (failGet) {
                throw new RuntimeException("redis get failed");
            }
            check("get");
            return values.get(key);
        }

        @Override
        public boolean delete(String key) {
            check("delete");
            locks.remove(key);
            return true;
        }

        @Override
        public boolean bindSession(String key, String token, String sessionId,
                                   long updatedAtMillis, Duration ttl) {
            check("bindSession");
            String raw = values.get(key);
            if (raw == null) {
                return false;
            }
            SubagentRecord cur = parse(raw);
            if (!token.equals(cur.token())) {
                return false;
            }
            values.put(key, write(new SubagentRecord(cur.name(), cur.role(), cur.task(),
                    sessionId, cur.status(), cur.depth(), cur.parentName(), cur.token(),
                    cur.createdAt(), updatedAtMillis, cur.lastResponse())));
            return true;
        }

        @Override
        public boolean transition(String key, String lockKey, String token,
                                  String expectedStatus, String newStatus, String response,
                                  long updatedAtMillis, Duration ttl) {
            check("transition");
            String raw = values.get(key);
            if (raw == null) {
                return false;
            }
            SubagentRecord cur = parse(raw);
            if (!token.equals(cur.token()) || "STOPPED".equals(cur.status())) {
                return false;
            }
            if (expectedStatus != null && !expectedStatus.isEmpty()
                    && !expectedStatus.equals(cur.status())) {
                return false;
            }
            values.put(key, write(new SubagentRecord(cur.name(), cur.role(), cur.task(),
                    cur.sessionId(), newStatus, cur.depth(), cur.parentName(), cur.token(),
                    cur.createdAt(), updatedAtMillis, response)));
            locks.remove(lockKey);
            return true;
        }

        @Override
        public boolean stopIfRunning(String key, String lockKey, String token,
                                     long updatedAtMillis, Duration ttl) {
            check("stopIfRunning");
            String raw = values.get(key);
            if (raw == null) {
                return false;
            }
            SubagentRecord cur = parse(raw);
            if (!token.equals(cur.token()) || !"RUNNING".equals(cur.status())) {
                return false;
            }
            values.put(key, write(new SubagentRecord(cur.name(), cur.role(), cur.task(),
                    cur.sessionId(), "STOPPED", cur.depth(), cur.parentName(), cur.token(),
                    cur.createdAt(), updatedAtMillis, cur.lastResponse())));
            locks.remove(lockKey);
            return true;
        }

        @Override
        public boolean renewIfRunning(String key, String lockKey, String token,
                                      long updatedAtMillis, Duration stateTtl, Duration lockTtl) {
            check("renewIfRunning");
            String raw = values.get(key);
            if (raw == null) {
                return false;
            }
            SubagentRecord cur = parse(raw);
            if (!token.equals(cur.token()) || !"RUNNING".equals(cur.status())) {
                return false;
            }
            renewCount.incrementAndGet();
            values.put(key, write(new SubagentRecord(cur.name(), cur.role(), cur.task(),
                    cur.sessionId(), cur.status(), cur.depth(), cur.parentName(), cur.token(),
                    cur.createdAt(), updatedAtMillis, cur.lastResponse())));
            return true;
        }

        @Override
        public void indexAdd(String indexKey, String name, Duration ttl) {
            check("indexAdd");
            sets.computeIfAbsent(indexKey, k -> new LinkedHashSet<>()).add(name);
        }

        @Override
        public Set<String> indexMembers(String indexKey) {
            check("indexMembers");
            return new HashSet<>(sets.getOrDefault(indexKey, Set.of()));
        }

        Set<String> index(String key) {
            return sets.getOrDefault(key, Set.of());
        }
    }
}
