package uct8086.ai.core.engine;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-request mutable counters for the agent loop, shared between the Spring AI
 * tool-calling advisor (model turns) and the tool-callback wrappers (tool
 * invocations). Counters are thread-safe because streaming tool execution runs on
 * Reactor's {@code boundedElastic} scheduler while model-call hooks may run on
 * other threads.
 *
 * <p>Each request creates its own instance, so nothing leaks across requests, and
 * counts already taken are retained on error/cancellation paths.
 */
public final class AgentLoopStats {

    private final AtomicInteger turns = new AtomicInteger();
    private final AtomicInteger toolCalls = new AtomicInteger();

    /** Record one model-call round (true turn, matching the synchronous advisor semantics). */
    public void incrementTurns() {
        turns.incrementAndGet();
    }

    /** Record one tool-callback execution (each invocation, including failures). */
    public void incrementToolCalls() {
        toolCalls.incrementAndGet();
    }

    /**
     * Atomically record one tool-callback execution only while the total stays within
     * {@code maxToolCalls} ({@code <= 0} = unlimited).
     *
     * @return {@code true} when the counter was incremented (call may proceed),
     *         {@code false} when the limit has already been reached
     */
    public boolean tryIncrementToolCalls(int maxToolCalls) {
        while (true) {
            int current = toolCalls.get();
            if (maxToolCalls > 0 && current >= maxToolCalls) {
                return false;
            }
            if (toolCalls.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    public int turns() {
        return turns.get();
    }

    public int toolCalls() {
        return toolCalls.get();
    }
}
