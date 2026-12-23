package uct8086.ai.observability;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * No-op trace recorder used when observability is disabled (also handy for tests /
 * lightweight callers). It never persists anything.
 */
public class NoopTraceRecorder implements TraceRecorder {

    @Override
    public boolean isEnabled() {
        return false;
    }

    @Override
    public TraceContext startTrace(String traceId, Long userId, String sessionId) {
        String id = traceId != null && !traceId.isBlank() ? traceId.trim() : UUID.randomUUID().toString();
        return new TraceContext(id, userId, sessionId, UUID.randomUUID().toString());
    }

    @Override
    public void record(String stage, String name, String status, Long durationMs,
                       Map<String, Object> attributes) {
        // no-op
    }

    @Override
    public void record(TraceContext context, String stage, String name, String status,
                       Long durationMs, Map<String, Object> attributes) {
        // no-op
    }

    @Override
    public void completeTrace(TraceContext context, String status, Long durationMs,
                              Map<String, Object> attributes) {
        // no-op
    }

    @Override
    public List<TraceEventEntity> findByTraceId(String traceId) {
        return List.of();
    }

    @Override
    public List<TraceEventEntity> findBySessionId(String sessionId, int limit) {
        return List.of();
    }
}
