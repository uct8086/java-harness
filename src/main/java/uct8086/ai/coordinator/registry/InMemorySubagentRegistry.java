package uct8086.ai.coordinator.registry;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import uct8086.ai.metrics.HarnessObservabilityMetrics;

/**
 * Process-local {@link SubagentRegistry} implementation. Used when
 * {@code registry-mode=memory}, when Redis is unavailable at startup in {@code auto}
 * mode, and as a best-effort runtime fallback for {@link RedisSubagentRegistry} during
 * Redis failures.
 *
 * <p>State is lost on process restart and is NOT visible to other instances. During a
 * Redis outage each instance therefore enforces RUNNING name conflicts only locally
 * (documented multi-replica degradation risk).
 */
public class InMemorySubagentRegistry implements SubagentRegistry {

    private static final Logger log = LoggerFactory.getLogger(InMemorySubagentRegistry.class);

    private final HarnessObservabilityMetrics metrics;

    private final Map<Long, ConcurrentHashMap<String, SubagentState>> byUser =
            new ConcurrentHashMap<>();

    public InMemorySubagentRegistry() {
        this(null);
    }

    public InMemorySubagentRegistry(HarnessObservabilityMetrics metrics) {
        this.metrics = metrics;
    }

    @Override
    public SubagentState reserve(Long userId, String name, String role, String task, int depth,
                                 String parentName) {
        ConcurrentHashMap<String, SubagentState> states =
                byUser.computeIfAbsent(userId, k -> new ConcurrentHashMap<>());
        long now = System.currentTimeMillis();
        SubagentState fresh = new SubagentState(userId, name, role,
                truncate(task, 500), Math.max(0, depth), parentName,
                UUID.randomUUID().toString(), now, null, Status.RUNNING, null, now);
        SubagentState result;
        try {
            result = states.compute(name, (k, prev) -> {
                if (prev != null && prev.status() == Status.RUNNING) {
                    throw new IllegalStateException(
                            "Sub-agent '" + name + "' is already running; wait for it, use send_message, "
                                    + "or task_stop it before re-spawning under the same name");
                }
                // Finished/stopped agents can be re-spawned: replace the stale entry.
                return fresh;
            });
        } catch (IllegalStateException e) {
            recordEvent("spawn", "rejected");
            throw e;
        }
        recordEvent("spawn", "success");
        log.debug("Sub-agent '{}' reserved (userId={}, depth={}, backend=memory)",
                name, userId, depth);
        return result;
    }

    @Override
    public void bindSession(SubagentState state, String sessionId) {
        if (state == null) {
            return;
        }
        synchronized (state) {
            state.setSessionId(sessionId);
            state.setUpdatedAt(System.currentTimeMillis());
        }
    }

    @Override
    public Optional<SubagentState> get(Long userId, String name) {
        ConcurrentHashMap<String, SubagentState> states = byUser.get(userId);
        return states == null ? Optional.empty() : Optional.ofNullable(states.get(name));
    }

    @Override
    public List<SubagentState> list(Long userId) {
        ConcurrentHashMap<String, SubagentState> states = byUser.get(userId);
        return states == null ? List.of() : List.copyOf(states.values());
    }

    @Override
    public boolean markCompleted(SubagentState state, String response) {
        if (state == null) {
            return false;
        }
        synchronized (state) {
            if (state.status() == Status.STOPPED) {
                log.info("Sub-agent '{}' result discarded: already STOPPED", state.name());
                return false;
            }
            log.info("Sub-agent '{}' → COMPLETED (sessionId={})", state.name(), state.sessionId());
            state.setStatus(Status.COMPLETED);
            state.setLastResponse(response);
            state.setUpdatedAt(System.currentTimeMillis());
            recordEvent("terminal", "completed");
            return true;
        }
    }

    @Override
    public boolean markFailed(SubagentState state, String error) {
        if (state == null) {
            return false;
        }
        synchronized (state) {
            if (state.status() == Status.STOPPED) {
                log.info("Sub-agent '{}' failure discarded: already STOPPED", state.name());
                return false;
            }
            log.warn("Sub-agent '{}' → FAILED: {}", state.name(), error);
            state.setStatus(Status.FAILED);
            state.setLastResponse(error);
            state.setUpdatedAt(System.currentTimeMillis());
            recordEvent("terminal", "failed");
            return true;
        }
    }

    @Override
    public void markStopped(SubagentState state) {
        if (state == null) {
            return;
        }
        Future<?> future;
        synchronized (state) {
            log.info("Sub-agent '{}' → STOPPED (cancelling execution handle)", state.name());
            state.setStatus(Status.STOPPED);
            state.setUpdatedAt(System.currentTimeMillis());
            future = state.future();
            recordEvent("cancel", "stopped");
        }
        if (future != null) {
            future.cancel(true);
        }
    }

    @Override
    public void attachFuture(SubagentState state, Future<?> future) {
        if (state != null) {
            state.attachFuture(future);
        }
    }

    @Override
    public String backendMode() {
        return "memory";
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

    /** True when the fallback holds the exact token (used by Redis degradation path). */
    boolean containsToken(SubagentState state) {
        if (state == null || state.userId() == null) {
            return false;
        }
        ConcurrentHashMap<String, SubagentState> states = byUser.get(state.userId());
        if (states == null) {
            return false;
        }
        SubagentState current = states.get(state.name());
        return current != null && state.token() != null && state.token().equals(current.token());
    }

    /** Import a state that was previously Redis-backed into the local fallback map. */
    SubagentState ensureState(SubagentState state) {
        if (state == null || state.userId() == null) {
            return state;
        }
        ConcurrentHashMap<String, SubagentState> states =
                byUser.computeIfAbsent(state.userId(), k -> new ConcurrentHashMap<>());
        return states.compute(state.name(), (k, prev) -> {
            if (prev != null && state.token() != null && state.token().equals(prev.token())) {
                return prev;
            }
            if (prev != null && prev.status() == Status.RUNNING
                    && state.status() == Status.RUNNING) {
                return prev;
            }
            return state;
        });
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
