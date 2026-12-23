package uct8086.ai.observability;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import uct8086.ai.auth.service.CurrentUser;

import java.io.IOException;
import java.util.UUID;

/**
 * HTTP entry filter for trace propagation: reads or generates {@code X-Trace-Id},
 * writes it back as a response header, binds a {@link TraceContext} (ThreadLocal + MDC
 * {@code traceId/sessionId/userId}) for the request, and clears it when the request
 * thread finishes. Streaming work on other threads propagates the captured context
 * explicitly (see AgentEngine).
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class TraceFilter extends OncePerRequestFilter {

    public static final String HEADER_TRACE_ID = "X-Trace-Id";
    public static final String HEADER_SESSION_ID = "X-Session-Id";

    private final TraceRecorder traceRecorder;

    public TraceFilter(TraceRecorder traceRecorder) {
        this.traceRecorder = traceRecorder;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String incoming = request.getHeader(HEADER_TRACE_ID);
        Long userId = null;
        try {
            userId = CurrentUser.id();
        } catch (Exception ignored) {
            // unauthenticated / public endpoints: leave userId null
        }
        String sessionId = request.getParameter("sessionId");
        if (sessionId == null || sessionId.isBlank()) {
            sessionId = request.getHeader(HEADER_SESSION_ID);
        }
        TraceContext context = null;
        if (traceRecorder != null) {
            context = traceRecorder.startTrace(incoming, userId, sessionId);
        }
        if (context == null) {
            String traceId = incoming != null && !incoming.isBlank()
                    ? incoming.trim() : UUID.randomUUID().toString();
            context = new TraceContext(traceId, userId, sessionId, UUID.randomUUID().toString());
        }
        TraceContextHolder.start(context);
        response.setHeader(HEADER_TRACE_ID, context.traceId());
        try {
            filterChain.doFilter(request, response);
        } finally {
            TraceContextHolder.clear();
        }
    }
}
