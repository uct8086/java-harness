package uct8086.ai.observability;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class TraceContextTest {

    @AfterEach
    void tearDown() {
        TraceContextHolder.clear();
    }

    @Test
    void startSetsThreadLocalAndMdcAndClearRemovesThem() {
        TraceContext ctx = new TraceContext("trace-1", 7L, "s1", "span-1");
        TraceContextHolder.start(ctx);

        assertThat(TraceContextHolder.get()).isEqualTo(ctx);
        assertThat(TraceContextHolder.current()).contains(ctx);
        assertThat(TraceContextHolder.traceId()).isEqualTo("trace-1");
        assertThat(MDC.get("traceId")).isEqualTo("trace-1");
        assertThat(MDC.get("sessionId")).isEqualTo("s1");
        assertThat(MDC.get("userId")).isEqualTo("7");

        TraceContextHolder.updateUser(8L);
        TraceContextHolder.updateSession("s2");
        assertThat(TraceContextHolder.get().userId()).isEqualTo(8L);
        assertThat(TraceContextHolder.get().sessionId()).isEqualTo("s2");
        assertThat(MDC.get("userId")).isEqualTo("8");
        assertThat(MDC.get("sessionId")).isEqualTo("s2");
        assertThat(MDC.get("traceId")).isEqualTo("trace-1");

        TraceContextHolder.clear();
        assertThat(TraceContextHolder.get()).isNull();
        assertThat(TraceContextHolder.current()).isEmpty();
        assertThat(MDC.get("traceId")).isNull();
        assertThat(MDC.get("sessionId")).isNull();
        assertThat(MDC.get("userId")).isNull();
    }

    @Test
    void startNullClearsContext() {
        TraceContextHolder.start(new TraceContext("t", 1L, "s", "sp"));
        TraceContextHolder.start(null);

        assertThat(TraceContextHolder.current()).isEmpty();
        assertThat(MDC.get("traceId")).isNull();
    }

    @Test
    void explicitContextCanBePropagatedToAnotherThread() throws Exception {
        TraceContext ctx = new TraceContext("trace-async", 7L, "s1", "root");
        AtomicReference<TraceContext> observed = new AtomicReference<>();
        AtomicReference<String> observedMdc = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            TraceContextHolder.start(ctx);
            try {
                observed.set(TraceContextHolder.get());
                observedMdc.set(MDC.get("traceId"));
            } finally {
                TraceContextHolder.clear();
            }
        });
        worker.start();
        worker.join(5000);

        assertThat(observed.get()).isEqualTo(ctx);
        assertThat(observedMdc.get()).isEqualTo("trace-async");
        assertThat(TraceContextHolder.current()).isEmpty();
        assertThat(MDC.get("traceId")).isNull();
    }

    @Test
    void noopRecorderNeverPersistsAndStillReturnsContext() {
        NoopTraceRecorder noop = new NoopTraceRecorder();
        assertThat(noop.isEnabled()).isFalse();
        assertThat(noop.startTrace("t1", 7L, "s1").traceId()).isEqualTo("t1");
        noop.record("stage", "name", "ok", 1L, java.util.Map.of());
        noop.completeTrace(noop.startTrace(null, 7L, "s1"), "ok", 1L, java.util.Map.of());
        assertThat(noop.findByTraceId("t1")).isEmpty();
        assertThat(noop.findBySessionId("s1", 10)).isEmpty();
    }
}
