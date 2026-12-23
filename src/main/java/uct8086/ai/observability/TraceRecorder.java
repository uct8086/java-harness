package uct8086.ai.observability;

import java.util.List;
import java.util.Map;

/**
 * Full-flow trace recorder abstraction (interface so services can be unit-tested with a
 * mock/in-memory recorder). Implementations must never throw into business code.
 */
public interface TraceRecorder {

    /** Whether trace recording is enabled by configuration. */
    boolean isEnabled();

    /**
     * Start a request trace. {@code traceId} may be an incoming {@code X-Trace-Id};
     * when blank/invalid a UUID is generated. Never returns null.
     */
    TraceContext startTrace(String traceId, Long userId, String sessionId);

    /** Record an event using the current thread's trace context (or a fallback id). */
    void record(String stage, String name, String status, Long durationMs, Map<String, Object> attributes);

    /** Record an event using an explicit trace context (for async/streaming threads). */
    void record(TraceContext context, String stage, String name, String status,
                Long durationMs, Map<String, Object> attributes);

    /** Record the {@code request.complete} terminal event for a trace context. */
    void completeTrace(TraceContext context, String status, Long durationMs, Map<String, Object> attributes);

    /** Query all events of one trace ordered by insertion time. */
    List<TraceEventEntity> findByTraceId(String traceId);

    /** Query recent events of one session (newest first). */
    List<TraceEventEntity> findBySessionId(String sessionId, int limit);
}
