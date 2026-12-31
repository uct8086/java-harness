package uct8086.ai.coordinator.registry;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Future;

/**
 * Registry of sub-agents spawned through the orchestration tools
 * ({@code agent} / {@code send_message} / {@code task_stop}), keyed by user id and agent
 * name.
 *
 * <p>Two implementations are provided:
 * <ul>
 *   <li>{@link RedisSubagentRegistry} — distributed state in Redis (cross-instance
 *       visibility, atomic claim/reuse, TTL + heartbeat, conditional terminal
 *       transitions). Selected automatically when Redis is reachable
 *       ({@code uct8086.ai.orchestration.registry-mode=auto|redis}).</li>
 *   <li>{@link InMemorySubagentRegistry} — process-local fallback when Redis is
 *       disabled/unavailable (state is lost on restart and not shared across
 *       instances; a warning is logged when auto-fallback happens).</li>
 * </ul>
 *
 * <p>States and transitions (STOPPED is terminal and wins over late results):
 * <pre>
 *   RUNNING --&gt; COMPLETED | FAILED | STOPPED
 * </pre>
 * Finished (terminal) agents may be re-spawned under the same name; a RUNNING agent
 * with the same name is rejected with the historical {@link IllegalStateException}.
 */
public interface SubagentRegistry {

    /** Lifecycle status of a spawned sub-agent. */
    enum Status { RUNNING, COMPLETED, FAILED, STOPPED }

    /** Tracking record for one spawned sub-agent (shared snapshot or local state). */
    final class SubagentState {
        private final Long userId;
        private final String name;
        private final String role;
        private final String task;
        private final int depth;
        private final String parentName;
        private final String token;
        private final long createdAt;
        private volatile String sessionId;
        private volatile Status status;
        private volatile String lastResponse;
        private volatile long updatedAt;
        private volatile Future<?> future;

        /** Backward-compatible constructor (legacy generation / tests). */
        public SubagentState(String name, String role, String sessionId) {
            this(null, name, role, null, 0, null, null, System.currentTimeMillis(),
                    sessionId, Status.RUNNING, null, System.currentTimeMillis());
        }

        SubagentState(Long userId, String name, String role, String task, int depth,
                      String parentName, String token, long createdAt, String sessionId,
                      Status status, String lastResponse, long updatedAt) {
            this.userId = userId;
            this.name = name;
            this.role = role;
            this.task = task;
            this.depth = depth;
            this.parentName = parentName;
            this.token = token;
            this.createdAt = createdAt;
            this.sessionId = sessionId;
            this.status = status == null ? Status.RUNNING : status;
            this.lastResponse = lastResponse;
            this.updatedAt = updatedAt;
        }

        public Long userId() { return userId; }
        public String name() { return name; }
        public String role() { return role; }
        public String task() { return task; }
        public int depth() { return depth; }
        public String parentName() { return parentName; }
        public String token() { return token; }
        public long createdAtMillis() { return createdAt; }
        public long updatedAtMillis() { return updatedAt; }
        public String sessionId() { return sessionId; }
        public Status status() { return status; }
        public String lastResponse() { return lastResponse; }
        public Future<?> future() { return future; }

        /** Attach the execution handle of a background run (for send_message/task_stop). */
        public void attachFuture(Future<?> future) { this.future = future; }

        void setSessionId(String sessionId) { this.sessionId = sessionId; }
        void setStatus(Status status) { this.status = status; }
        void setLastResponse(String lastResponse) { this.lastResponse = lastResponse; }
        void setUpdatedAt(long updatedAt) { this.updatedAt = updatedAt; }

        String key() {
            return userId + ":" + name;
        }
    }

    /**
     * Atomically claim the RUNNING slot for {@code userId+name} before creating the
     * sub-agent session. Rejects a still-RUNNING duplicate with
     * {@link IllegalStateException}; a terminal entry may be replaced.
     */
    SubagentState reserve(Long userId, String name, String role, String task, int depth,
                          String parentName);

    /** Convenience overload without task/parent metadata. */
    default SubagentState reserve(Long userId, String name, String role, int depth) {
        return reserve(userId, name, role, null, depth, null);
    }

    /** Backward-compatible overload without depth/parent metadata (depth defaults to 1). */
    default SubagentState reserve(Long userId, String name, String role, String task) {
        return reserve(userId, name, role, task, 1, null);
    }

    /** Bind the created sub-agent session id to a previously reserved state. */
    void bindSession(SubagentState state, String sessionId);

    /** Backward-compatible register (reserve + bind session at depth 1). */
    default SubagentState register(Long userId, String name, String role, String sessionId) {
        return register(userId, name, role, sessionId, 1);
    }

    /** Register a freshly spawned sub-agent at the given depth. */
    default SubagentState register(Long userId, String name, String role, String sessionId,
                                   int depth) {
        SubagentState state = reserve(userId, name, role, null, depth, null);
        bindSession(state, sessionId);
        return state;
    }

    /** Look up a spawned sub-agent by name (Redis state wins when available). */
    Optional<SubagentState> get(Long userId, String name);

    /** List the sub-agents spawned for a user (for diagnostics). */
    List<SubagentState> list(Long userId);

    /** Mark the agent as finished successfully. No-op (false) if it was already STOPPED. */
    boolean markCompleted(SubagentState state, String response);

    /** Mark the agent as failed. No-op (false) if it was already STOPPED. */
    boolean markFailed(SubagentState state, String error);

    /** Mark the agent as stopped (terminal). Cancels its local execution handle if any. */
    void markStopped(SubagentState state);

    default boolean markCompleted(Long userId, String name, String response) {
        return get(userId, name).map(s -> markCompleted(s, response)).orElse(false);
    }

    default boolean markFailed(Long userId, String name, String error) {
        return get(userId, name).map(s -> markFailed(s, error)).orElse(false);
    }

    default void markStopped(Long userId, String name) {
        get(userId, name).ifPresent(this::markStopped);
    }

    /** Attach the local execution handle of a background run (same-instance fast wait). */
    default void attachFuture(SubagentState state, Future<?> future) {
        if (state != null) {
            state.attachFuture(future);
        }
    }

    default boolean isRunning(Long userId, String name) {
        return get(userId, name).map(s -> s.status() == Status.RUNNING).orElse(false);
    }

    /** Active backend: {@code redis} or {@code memory}. */
    String backendMode();

    /** Release background resources (heartbeat scheduler, etc.). */
    default void close() {
    }
}
