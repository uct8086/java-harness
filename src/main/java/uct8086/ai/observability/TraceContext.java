package uct8086.ai.observability;

/**
 * Request-scoped trace context propagated through ThreadLocal/MDC for servlet threads
 * and passed explicitly to async/Reactor/streaming callbacks.
 *
 * @param traceId   request-level trace id (from {@code X-Trace-Id} header or UUID)
 * @param userId    current user id (nullable)
 * @param sessionId current conversation session id (nullable)
 * @param spanId    root span id of this request (used as parentSpanId for child events)
 */
public record TraceContext(String traceId, Long userId, String sessionId, String spanId) {

    public TraceContext withUserId(Long userId) {
        return new TraceContext(traceId, userId, sessionId, spanId);
    }

    public TraceContext withSessionId(String sessionId) {
        return new TraceContext(traceId, userId, sessionId, spanId);
    }

    public TraceContext withUserAndSession(Long userId, String sessionId) {
        return new TraceContext(traceId, userId,
                sessionId != null && !sessionId.isBlank() ? sessionId : this.sessionId, spanId);
    }
}
