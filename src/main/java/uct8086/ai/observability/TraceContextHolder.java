package uct8086.ai.observability;

import org.slf4j.MDC;

import java.util.Optional;

/**
 * ThreadLocal + SLF4J MDC holder for the active {@link TraceContext}.
 *
 * <p>MDC keys: {@code traceId}, {@code sessionId}, {@code userId}. Servlet threads set
 * and clear this in {@link TraceFilter}; async/streaming tasks must capture the context
 * and call {@link #start(TraceContext)} / {@link #clear()} on their own thread.
 */
public final class TraceContextHolder {

    public static final String MDC_TRACE_ID = "traceId";
    public static final String MDC_SESSION_ID = "sessionId";
    public static final String MDC_USER_ID = "userId";

    private static final ThreadLocal<TraceContext> CURRENT = new ThreadLocal<>();

    private TraceContextHolder() {
    }

    /** Bind a context to the current thread and mirror it into MDC. */
    public static void start(TraceContext context) {
        if (context == null) {
            clear();
            return;
        }
        CURRENT.set(context);
        putMdc(context);
    }

    public static TraceContext get() {
        return CURRENT.get();
    }

    public static Optional<TraceContext> current() {
        return Optional.ofNullable(CURRENT.get());
    }

    public static String traceId() {
        TraceContext ctx = CURRENT.get();
        return ctx == null ? null : ctx.traceId();
    }

    public static void updateUser(Long userId) {
        TraceContext ctx = CURRENT.get();
        if (ctx == null) {
            return;
        }
        TraceContext updated = ctx.withUserId(userId);
        CURRENT.set(updated);
        putMdc(updated);
    }

    public static void updateSession(String sessionId) {
        TraceContext ctx = CURRENT.get();
        if (ctx == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        TraceContext updated = ctx.withSessionId(sessionId);
        CURRENT.set(updated);
        putMdc(updated);
    }

    /** Remove the ThreadLocal and MDC keys for the current thread. */
    public static void clear() {
        CURRENT.remove();
        clearMdc();
    }

    public static void putMdc(TraceContext context) {
        if (context == null) {
            clearMdc();
            return;
        }
        putOrRemove(MDC_TRACE_ID, context.traceId());
        putOrRemove(MDC_SESSION_ID, context.sessionId());
        putOrRemove(MDC_USER_ID, context.userId() == null ? null : String.valueOf(context.userId()));
    }

    public static void clearMdc() {
        MDC.remove(MDC_TRACE_ID);
        MDC.remove(MDC_SESSION_ID);
        MDC.remove(MDC_USER_ID);
    }

    private static void putOrRemove(String key, String value) {
        if (value == null || value.isBlank()) {
            MDC.remove(key);
        } else {
            MDC.put(key, value);
        }
    }
}
