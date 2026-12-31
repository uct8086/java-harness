package uct8086.ai.coordinator.registry;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.metrics.HarnessObservabilityMetrics;

/**
 * Distributed {@link SubagentRegistry} backed by Redis.
 *
 * <p>Key layout:
 * <pre>
 *   harness:subagent:{userId}:{name}        -> JSON state (role/task/sessionId/status/depth/...)
 *   harness:subagent:lock:{userId}:{name}   -> claim token (SET NX PX; released on terminal transition)
 *   harness:subagent:index:{userId}         -> SET of sub-agent names (diagnostic listing)
 * </pre>
 *
 * <p>Semantics:
 * <ul>
 *   <li><b>Atomic claim</b>: {@code SET harness:subagent:lock:{userId}:{name} token NX PX lockTtl}
 *       rejects a duplicate spawn while RUNNING (same {@link IllegalStateException} message as
 *       the historical in-memory registry). A terminal transition releases the claim lock,
 *       so the name can be re-used immediately.</li>
 *   <li><b>Generation token</b>: every spawn has a unique token; terminal transitions are
 *       Lua compare-by-token scripts, so a late result/failure from an older generation can
 *       never overwrite STOPPED or a newer spawn under the same name.</li>
 *   <li><b>TTL / heartbeat</b>: RUNNING state TTL = {@code subagent-ttl-seconds} (default
 *       1800s); a local heartbeat every {@code subagent-heartbeat-seconds} (default 30s)
 *       refreshes the state + claim lock. The claim lock TTL is
 *       {@code min(subagent-ttl-seconds, max(60s, 3 * heartbeat))}, so a crashed instance
 *       frees the name within ~90s while a live one keeps renewing. Terminal state is kept
 *       for {@code subagent-terminal-ttl-seconds} (default 86400s) so send_message can
 *       continue the conversation much later.</li>
 *   <li><b>Degradation</b>: any Redis error logs a warning and delegates that operation to
 *       an internal {@link InMemorySubagentRegistry} fallback; tool execution is never
 *       aborted. During a Redis outage conflict detection is local-only and remote instances
 *       cannot see the degraded state (documented multi-replica risk).</li>
 * </ul>
 */
public class RedisSubagentRegistry implements SubagentRegistry {

    private static final Logger log = LoggerFactory.getLogger(RedisSubagentRegistry.class);

    private static final String KEY_PREFIX = "harness:subagent:";
    private static final String LOCK_PREFIX = "harness:subagent:lock:";
    private static final String INDEX_PREFIX = "harness:subagent:index:";

    private final SubagentRedisOps ops;
    private final ObjectMapper objectMapper;
    private final InMemorySubagentRegistry fallback = new InMemorySubagentRegistry();
    private final Duration runningTtl;
    private final Duration terminalTtl;
    private final Duration claimLockTtl;
    private final long heartbeatSeconds;
    private final HarnessObservabilityMetrics metrics;

    /** Locally owned RUNNING states, renewed by the heartbeat scheduler. */
    private final Map<String, SubagentState> ownedRunning = new ConcurrentHashMap<>();
    /** Local background execution handles keyed by userId:name (fast same-instance wait). */
    private final Map<String, Future<?>> localFutures = new ConcurrentHashMap<>();
    private ScheduledExecutorService heartbeatScheduler;

    public RedisSubagentRegistry(StringRedisTemplate redisTemplate, ObjectMapper objectMapper,
                                 HarnessProperties properties) {
        this(redisTemplate, objectMapper, properties, null);
    }

    public RedisSubagentRegistry(StringRedisTemplate redisTemplate, ObjectMapper objectMapper,
                                 HarnessProperties properties,
                                 HarnessObservabilityMetrics metrics) {
        this(new StringRedisSubagentOps(redisTemplate), objectMapper, properties, metrics);
    }

    RedisSubagentRegistry(SubagentRedisOps ops, ObjectMapper objectMapper,
                          HarnessProperties properties) {
        this(ops, objectMapper, properties, null);
    }

    RedisSubagentRegistry(SubagentRedisOps ops, ObjectMapper objectMapper,
                          HarnessProperties properties,
                          HarnessObservabilityMetrics metrics) {
        this.ops = ops;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        HarnessProperties.Orchestration orchestration = properties != null
                ? properties.getOrchestration() : new HarnessProperties.Orchestration();
        long ttl = Math.max(1L, orchestration.getSubagentTtlSeconds());
        long heartbeat = Math.max(1L, orchestration.getSubagentHeartbeatSeconds());
        long terminal = Math.max(ttl, orchestration.getSubagentTerminalTtlSeconds());
        this.runningTtl = Duration.ofSeconds(ttl);
        this.terminalTtl = Duration.ofSeconds(terminal);
        this.heartbeatSeconds = heartbeat;
        this.claimLockTtl = Duration.ofSeconds(Math.min(ttl, Math.max(60L, heartbeat * 3L)));
        this.metrics = metrics;
    }

    private static String stateKey(Long userId, String name) {
        return KEY_PREFIX + userId + ":" + name;
    }

    private static String lockKey(Long userId, String name) {
        return LOCK_PREFIX + userId + ":" + name;
    }

    private static String indexKey(Long userId) {
        return INDEX_PREFIX + userId;
    }

    @Override
    public SubagentState reserve(Long userId, String name, String role, String task, int depth,
                                 String parentName) {
        if (userId == null || name == null || name.isBlank()) {
            throw new IllegalStateException("Sub-agent userId and name are required");
        }
        String token = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        String taskSummary = truncate(task, 500);
        String sk = stateKey(userId, name);
        String lk = lockKey(userId, name);
        SubagentRecord record = new SubagentRecord(name, role, taskSummary, null,
                Status.RUNNING.name(), Math.max(0, depth), parentName, token, now, now, null);
        String json = write(record);
        try {
            boolean acquired = ops.setIfAbsent(lk, token, claimLockTtl);
            if (!acquired) {
                recordEvent("spawn", "rejected");
                throw new IllegalStateException(alreadyRunningMessage(name));
            }
            try {
                ops.set(sk, json, runningTtl);
            } catch (Exception e) {
                safeDeleteLock(lk);
                throw e;
            }
            try {
                ops.indexAdd(indexKey(userId), name, terminalTtl);
            } catch (Exception e) {
                log.warn("[SUBAGENT] Redis index update failed userId={} name={}: {}",
                        userId, name, e.getMessage());
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.warn("[SUBAGENT] Redis reserve failed userId={} name={}: {}; "
                            + "falling back to in-memory registry (conflict detection is local only)",
                    userId, name, e.getMessage());
            try {
                SubagentState state = fallback.reserve(userId, name, role, task, depth, parentName);
                recordEvent("spawn", "success");
                return state;
            } catch (IllegalStateException conflict) {
                recordEvent("spawn", "rejected");
                throw conflict;
            }
        }
        SubagentState state = record.toState(userId);
        ownedRunning.put(state.key(), state);
        ensureHeartbeatStarted();
        recordEvent("spawn", "success");
        log.debug("[SUBAGENT] reserved name={} userId={} depth={} backend=redis",
                name, userId, depth);
        return state;
    }

    @Override
    public void bindSession(SubagentState state, String sessionId) {
        if (state == null) {
            return;
        }
        long now = System.currentTimeMillis();
        state.setSessionId(sessionId);
        state.setUpdatedAt(now);
        if (state.userId() == null || state.token() == null) {
            return;
        }
        if (fallback.containsToken(state)) {
            fallback.bindSession(state, sessionId);
            return;
        }
        try {
            boolean ok = ops.bindSession(stateKey(state.userId(), state.name()), state.token(),
                    sessionId, now, runningTtl);
            if (!ok) {
                log.debug("[SUBAGENT] bindSession no-op (token mismatch/expired) name={}",
                        state.name());
            }
        } catch (Exception e) {
            log.warn("[SUBAGENT] Redis bindSession failed name={}: {}; degrading to in-memory",
                    state.name(), e.getMessage());
            SubagentState fb = fallback.ensureState(state);
            fallback.bindSession(fb, sessionId);
        }
    }

    @Override
    public Optional<SubagentState> get(Long userId, String name) {
        if (userId == null || name == null) {
            return Optional.empty();
        }
        String sk = stateKey(userId, name);
        try {
            String raw = ops.get(sk);
            if (raw != null) {
                SubagentRecord rec = read(raw, name);
                if (rec != null) {
                    SubagentState state = rec.toState(userId);
                    // If a local degraded terminal update exists for the same token, prefer it
                    // (Redis was unreachable when the transition happened).
                    Optional<SubagentState> fb = fallback.get(userId, name);
                    if (fb.isPresent() && state.status() == Status.RUNNING
                            && state.token() != null && state.token().equals(fb.get().token())
                            && fb.get().status() != Status.RUNNING) {
                        attachLocalFuture(fb.get());
                        return fb;
                    }
                    attachLocalFuture(state);
                    if (state.status() != Status.RUNNING) {
                        ownedRunning.remove(state.key(), state);
                    }
                    return Optional.of(state);
                }
            }
        } catch (Exception e) {
            log.warn("[SUBAGENT] Redis get failed name={}: {}; using in-memory fallback",
                    name, e.getMessage());
            return fallback.get(userId, name);
        }
        Optional<SubagentState> fb = fallback.get(userId, name);
        fb.ifPresent(this::attachLocalFuture);
        return fb;
    }

    @Override
    public List<SubagentState> list(Long userId) {
        if (userId == null) {
            return List.of();
        }
        Map<String, SubagentState> merged = new LinkedHashMap<>();
        try {
            Set<String> names = ops.indexMembers(indexKey(userId));
            for (String name : names) {
                String raw = ops.get(stateKey(userId, name));
                if (raw == null) {
                    continue;
                }
                SubagentRecord rec = read(raw, name);
                if (rec != null) {
                    SubagentState state = rec.toState(userId);
                    attachLocalFuture(state);
                    merged.put(name, state);
                }
            }
        } catch (Exception e) {
            log.warn("[SUBAGENT] Redis list failed userId={}: {}; using in-memory fallback",
                    userId, e.getMessage());
            return fallback.list(userId);
        }
        for (SubagentState state : fallback.list(userId)) {
            merged.putIfAbsent(state.name(), state);
        }
        return List.copyOf(merged.values());
    }

    @Override
    public boolean markCompleted(SubagentState state, String response) {
        if (state == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (fallback.containsToken(state)) {
            boolean ok = fallback.markCompleted(state, response);
            if (ok) {
                removeOwned(state);
                recordEvent("terminal", "completed");
            }
            return ok;
        }
        try {
            boolean ok = ops.transition(stateKey(state.userId(), state.name()),
                    lockKey(state.userId(), state.name()), state.token(), "",
                    Status.COMPLETED.name(), response, now, terminalTtl);
            if (ok) {
                state.setStatus(Status.COMPLETED);
                state.setLastResponse(response);
                state.setUpdatedAt(now);
                removeOwned(state);
                recordEvent("terminal", "completed");
                log.info("Sub-agent '{}' → COMPLETED (sessionId={}, backend=redis)",
                        state.name(), state.sessionId());
            } else {
                log.info("Sub-agent '{}' result discarded: STOPPED/overwritten/expired",
                        state.name());
            }
            return ok;
        } catch (Exception e) {
            log.warn("[SUBAGENT] Redis markCompleted failed name={}: {}; degrading to in-memory",
                    state.name(), e.getMessage());
            SubagentState fb = fallback.ensureState(state);
            boolean ok = fallback.markCompleted(fb, response);
            if (ok) {
                removeOwned(state);
                recordEvent("terminal", "completed");
            }
            return ok;
        }
    }

    @Override
    public boolean markFailed(SubagentState state, String error) {
        if (state == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (fallback.containsToken(state)) {
            boolean ok = fallback.markFailed(state, error);
            if (ok) {
                removeOwned(state);
                recordEvent("terminal", "failed");
            }
            return ok;
        }
        try {
            boolean ok = ops.transition(stateKey(state.userId(), state.name()),
                    lockKey(state.userId(), state.name()), state.token(),
                    Status.RUNNING.name(), Status.FAILED.name(), error, now, terminalTtl);
            if (ok) {
                state.setStatus(Status.FAILED);
                state.setLastResponse(error);
                state.setUpdatedAt(now);
                removeOwned(state);
                recordEvent("terminal", "failed");
                log.warn("Sub-agent '{}' → FAILED: {} (backend=redis)", state.name(), error);
            } else {
                log.info("Sub-agent '{}' failure discarded: STOPPED/overwritten/expired",
                        state.name());
            }
            return ok;
        } catch (Exception e) {
            log.warn("[SUBAGENT] Redis markFailed failed name={}: {}; degrading to in-memory",
                    state.name(), e.getMessage());
            SubagentState fb = fallback.ensureState(state);
            boolean ok = fallback.markFailed(fb, error);
            if (ok) {
                removeOwned(state);
                recordEvent("terminal", "failed");
            }
            return ok;
        }
    }

    @Override
    public void markStopped(SubagentState state) {
        if (state == null) {
            return;
        }
        long now = System.currentTimeMillis();
        Future<?> future = state.future() != null ? state.future()
                : localFutures.get(state.key());
        boolean applied;
        if (fallback.containsToken(state)) {
            fallback.markStopped(state);
            applied = true;
        } else if (state.userId() == null || state.token() == null) {
            fallback.markStopped(state);
            applied = true;
        } else {
            try {
                applied = ops.stopIfRunning(stateKey(state.userId(), state.name()),
                        lockKey(state.userId(), state.name()), state.token(), now, terminalTtl);
                if (applied) {
                    state.setStatus(Status.STOPPED);
                    state.setUpdatedAt(now);
                    log.info("[SUBAGENT] '{}' → STOPPED (backend=redis)", state.name());
                } else {
                    log.info("[SUBAGENT] '{}' stop no-op (already terminal/expired/overwritten)",
                            state.name());
                }
            } catch (Exception e) {
                log.warn("[SUBAGENT] Redis markStopped failed name={}: {}; degrading to in-memory",
                        state.name(), e.getMessage());
                SubagentState fb = fallback.ensureState(state);
                fallback.markStopped(fb);
                state.setStatus(Status.STOPPED);
                state.setUpdatedAt(now);
                applied = true;
            }
        }
        if (future != null) {
            future.cancel(true);
        }
        if (applied) {
            recordEvent("cancel", "stopped");
            removeOwned(state);
            localFutures.remove(state.key());
        }
    }

    @Override
    public void attachFuture(SubagentState state, Future<?> future) {
        if (state == null) {
            return;
        }
        state.attachFuture(future);
        if (state.key() != null) {
            if (future == null) {
                localFutures.remove(state.key());
            } else {
                localFutures.put(state.key(), future);
            }
        }
    }

    @Override
    public String backendMode() {
        return "redis";
    }

    private void recordEvent(String action, String outcome) {
        try {
            if (metrics != null) {
                metrics.recordSubagentEvent(action, outcome, backendMode());
            }
        } catch (Exception ignored) {
            // metrics must never affect subagent orchestration
        }
    }

    @Override
    @PreDestroy
    public void close() {
        ScheduledExecutorService scheduler = heartbeatScheduler;
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    private void attachLocalFuture(SubagentState state) {
        Future<?> future = localFutures.get(state.key());
        if (future != null) {
            state.attachFuture(future);
        }
    }

    private void removeOwned(SubagentState state) {
        if (state == null) {
            return;
        }
        ownedRunning.remove(state.key());
        localFutures.remove(state.key());
    }

    private synchronized void ensureHeartbeatStarted() {
        if (heartbeatScheduler != null) {
            return;
        }
        heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "uct8086-subagent-heartbeat");
            t.setDaemon(true);
            return t;
        });
        heartbeatScheduler.scheduleWithFixedDelay(this::heartbeatOnce, heartbeatSeconds,
                heartbeatSeconds, TimeUnit.SECONDS);
    }

    private void heartbeatOnce() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, SubagentState> entry : ownedRunning.entrySet()) {
            SubagentState state = entry.getValue();
            if (state.status() != Status.RUNNING || state.userId() == null
                    || state.token() == null) {
                ownedRunning.remove(entry.getKey(), state);
                continue;
            }
            try {
                boolean ok = ops.renewIfRunning(stateKey(state.userId(), state.name()),
                        lockKey(state.userId(), state.name()), state.token(), now,
                        runningTtl, claimLockTtl);
                if (ok) {
                    state.setUpdatedAt(now);
                } else {
                    // Stopped/overwritten/expired in Redis: remove from owned set and cancel
                    // the local execution handle so the old run stops cooperatively.
                    ownedRunning.remove(entry.getKey(), state);
                    Future<?> future = localFutures.get(entry.getKey());
                    if (future != null && !future.isDone()) {
                        log.info("[SUBAGENT] heartbeat lost ownership of '{}' (stopped or "
                                + "replaced); cancelling local run", state.name());
                        future.cancel(true);
                    }
                }
            } catch (Exception e) {
                log.warn("[SUBAGENT] heartbeat failed name={}: {}", state.name(), e.getMessage());
            }
        }
    }

    private void safeDeleteLock(String lockKey) {
        try {
            ops.delete(lockKey);
        } catch (Exception ignored) {
            // lock expires via TTL
        }
    }

    private String write(SubagentRecord record) {
        try {
            return objectMapper.writeValueAsString(record);
        } catch (Exception e) {
            throw new IllegalStateException("failed to serialize sub-agent state: "
                    + e.getMessage(), e);
        }
    }

    private SubagentRecord read(String raw, String name) {
        try {
            return objectMapper.readValue(raw, SubagentRecord.class);
        } catch (Exception e) {
            log.warn("[SUBAGENT] failed to parse Redis state name={}: {}", name, e.getMessage());
            return null;
        }
    }

    private static String alreadyRunningMessage(String name) {
        return "Sub-agent '" + name + "' is already running; wait for it, use send_message, "
                + "or task_stop it before re-spawning under the same name";
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
