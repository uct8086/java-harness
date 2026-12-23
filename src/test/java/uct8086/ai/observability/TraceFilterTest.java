package uct8086.ai.observability;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class TraceFilterTest {

    @Test
    void readsOrGeneratesTraceIdWritesHeaderAndClearsContextAfterRequest() throws Exception {
        TraceFilter filter = new TraceFilter(new NoopTraceRecorder());
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/knowledge/search");
        request.addHeader("X-Trace-Id", "incoming-trace-1");
        request.setParameter("sessionId", "s1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> traceInChain = new AtomicReference<>();
        AtomicReference<String> mdcInChain = new AtomicReference<>();
        AtomicReference<String> sessionInChain = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> {
            TraceContext ctx = TraceContextHolder.get();
            traceInChain.set(ctx == null ? null : ctx.traceId());
            sessionInChain.set(ctx == null ? null : ctx.sessionId());
            mdcInChain.set(MDC.get("traceId"));
        });

        assertThat(traceInChain.get()).isEqualTo("incoming-trace-1");
        assertThat(sessionInChain.get()).isEqualTo("s1");
        assertThat(mdcInChain.get()).isEqualTo("incoming-trace-1");
        assertThat(response.getHeader("X-Trace-Id")).isEqualTo("incoming-trace-1");
        assertThat(TraceContextHolder.current()).isEmpty();
        assertThat(MDC.get("traceId")).isNull();
    }

    @Test
    void generatesTraceIdWhenHeaderMissing() throws Exception {
        TraceFilter filter = new TraceFilter(new NoopTraceRecorder());
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/health");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {
            assertThat(TraceContextHolder.traceId()).isNotBlank();
        });

        assertThat(response.getHeader("X-Trace-Id")).isNotBlank();
        assertThat(TraceContextHolder.current()).isEmpty();
    }
}
