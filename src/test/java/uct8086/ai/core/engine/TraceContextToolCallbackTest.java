package uct8086.ai.core.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.observability.DefaultTraceRecorder;
import uct8086.ai.observability.TraceContext;
import uct8086.ai.observability.TraceContextHolder;
import uct8086.ai.observability.TraceEventEntity;
import uct8086.ai.observability.TraceEventMapper;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Verifies {@link TraceContextToolCallback}: tool execution on another thread (with a
 * stale or empty thread-local context) sees the captured parent trace in
 * {@link TraceContextHolder} and MDC, trace events recorded from inside the tool use the
 * same trace/user/session, and the execution context is restored/cleared afterwards on
 * both success and exception paths. Also verifies tool-call counting.
 */
class TraceContextToolCallbackTest {

    private static final TraceContext PARENT =
            new TraceContext("parent-trace", 7L, "sess-1", "root-span");

    @AfterEach
    void tearDown() {
        TraceContextHolder.clear();
    }

    private static ToolDefinition definition(String name) {
        return ToolDefinition.builder()
                .name(name)
                .description("test tool")
                .inputSchema("{}")
                .build();
    }

    private static ToolCallback recordingDelegate(DefaultTraceRecorder recorder,
                                                   AtomicReference<TraceContext> observedContext,
                                                   AtomicReference<String> observedMdcTrace,
                                                   AtomicReference<String> observedMdcSession) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition("knowledge_search");
            }

            @Override
            public String call(String toolInput) {
                observedContext.set(TraceContextHolder.get());
                observedMdcTrace.set(MDC.get("traceId"));
                observedMdcSession.set(MDC.get("sessionId"));
                recorder.record("knowledge_tool.search", "knowledge_search", "ok", 5L,
                        Map.of("query", "x"));
                return "ok";
            }
        };
    }

    @Test
    void toolExecutedOnAnotherThreadSeesParentTraceAndRestoresPreviousContext() throws Exception {
        TraceEventMapper mapper = mock(TraceEventMapper.class);
        DefaultTraceRecorder recorder = new DefaultTraceRecorder(mapper, new HarnessProperties(), new ObjectMapper());
        AtomicReference<TraceContext> insideContext = new AtomicReference<>();
        AtomicReference<String> insideMdcTrace = new AtomicReference<>();
        AtomicReference<String> insideMdcSession = new AtomicReference<>();
        AgentLoopStats stats = new AgentLoopStats();
        TraceContextToolCallback callback = new TraceContextToolCallback(
                recordingDelegate(recorder, insideContext, insideMdcTrace, insideMdcSession),
                PARENT, stats);

        TraceContext stale = new TraceContext("stale-trace", 99L, "old-sess", "old-span");
        AtomicReference<TraceContext> afterContext = new AtomicReference<>();
        AtomicReference<String> afterMdcTrace = new AtomicReference<>();
        AtomicReference<String> result = new AtomicReference<>();

        Thread worker = new Thread(() -> {
            TraceContextHolder.start(stale);
            try {
                result.set(callback.call("{\"query\":\"x\"}"));
                afterContext.set(TraceContextHolder.get());
                afterMdcTrace.set(MDC.get("traceId"));
            } finally {
                TraceContextHolder.clear();
            }
        });
        worker.start();
        worker.join(5000);

        assertThat(result.get()).isEqualTo("ok");
        assertThat(insideContext.get()).isEqualTo(PARENT);
        assertThat(insideMdcTrace.get()).isEqualTo("parent-trace");
        assertThat(insideMdcSession.get()).isEqualTo("sess-1");
        assertThat(afterContext.get()).isEqualTo(stale);
        assertThat(afterMdcTrace.get()).isEqualTo("stale-trace");
        assertThat(stats.toolCalls()).isEqualTo(1);

        ArgumentCaptor<TraceEventEntity> captor = ArgumentCaptor.forClass(TraceEventEntity.class);
        verify(mapper).insert(captor.capture());
        TraceEventEntity event = captor.getValue();
        assertThat(event.getTraceId()).isEqualTo("parent-trace");
        assertThat(event.getUserId()).isEqualTo(7L);
        assertThat(event.getSessionId()).isEqualTo("sess-1");
        assertThat(event.getStage()).isEqualTo("knowledge_tool.search");
        assertThat(event.getParentSpanId()).isEqualTo("root-span");
    }

    @Test
    void toolExecutedOnCleanThreadLeavesNoTraceContextBehind() throws Exception {
        TraceEventMapper mapper = mock(TraceEventMapper.class);
        DefaultTraceRecorder recorder = new DefaultTraceRecorder(mapper, new HarnessProperties(), new ObjectMapper());
        AtomicReference<TraceContext> insideContext = new AtomicReference<>();
        AtomicReference<String> insideMdcTrace = new AtomicReference<>();
        AtomicReference<String> insideMdcSession = new AtomicReference<>();
        AgentLoopStats stats = new AgentLoopStats();
        TraceContextToolCallback callback = new TraceContextToolCallback(
                recordingDelegate(recorder, insideContext, insideMdcTrace, insideMdcSession),
                PARENT, stats);

        AtomicReference<TraceContext> afterContext = new AtomicReference<>(PARENT);
        AtomicReference<String> afterMdcTrace = new AtomicReference<>("unset");
        Thread worker = new Thread(() -> {
            TraceContextHolder.clear();
            try {
                callback.call("{\"query\":\"x\"}");
                afterContext.set(TraceContextHolder.get());
                afterMdcTrace.set(MDC.get("traceId"));
            } finally {
                TraceContextHolder.clear();
            }
        });
        worker.start();
        worker.join(5000);

        assertThat(insideContext.get()).isEqualTo(PARENT);
        assertThat(insideMdcTrace.get()).isEqualTo("parent-trace");
        assertThat(afterContext.get()).isNull();
        assertThat(afterMdcTrace.get()).isNull();
        assertThat(stats.toolCalls()).isEqualTo(1);
    }

    @Test
    void exceptionPathRestoresOrClearsContextAndStillCountsInvocation() throws Exception {
        ToolCallback throwing = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition("knowledge_search");
            }

            @Override
            public String call(String toolInput) {
                assertThat(TraceContextHolder.traceId()).isEqualTo("parent-trace");
                throw new IllegalStateException("boom");
            }
        };
        AgentLoopStats stats = new AgentLoopStats();
        TraceContextToolCallback callback = new TraceContextToolCallback(throwing, PARENT, stats);

        TraceContext previous = new TraceContext("previous", 1L, "prev-sess", "prev-span");
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<TraceContext> afterContext = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            TraceContextHolder.start(previous);
            try {
                callback.call("{}");
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                afterContext.set(TraceContextHolder.get());
                TraceContextHolder.clear();
            }
        });
        worker.start();
        worker.join(5000);

        assertThat(failure.get()).isInstanceOf(IllegalStateException.class);
        assertThat(afterContext.get()).isEqualTo(previous);
        assertThat(stats.toolCalls()).isEqualTo(1);

        AtomicReference<Throwable> cleanFailure = new AtomicReference<>();
        AtomicReference<TraceContext> cleanAfter = new AtomicReference<>(PARENT);
        AtomicReference<String> cleanMdc = new AtomicReference<>("unset");
        Thread cleanWorker = new Thread(() -> {
            TraceContextHolder.clear();
            try {
                callback.call("{}");
            } catch (Throwable t) {
                cleanFailure.set(t);
            } finally {
                cleanAfter.set(TraceContextHolder.get());
                cleanMdc.set(MDC.get("traceId"));
            }
        });
        cleanWorker.start();
        cleanWorker.join(5000);

        assertThat(cleanFailure.get()).isInstanceOf(IllegalStateException.class);
        assertThat(cleanAfter.get()).isNull();
        assertThat(cleanMdc.get()).isNull();
        assertThat(stats.toolCalls()).isEqualTo(2);
    }

    @Test
    void toolContextOverloadAlsoBindsTraceAndCounts() {
        AtomicBoolean sawToolContext = new AtomicBoolean();
        AtomicReference<TraceContext> observed = new AtomicReference<>();
        ToolCallback delegate = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition("mcp_tool");
            }

            @Override
            public String call(String toolInput) {
                return "default";
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                sawToolContext.set(toolContext != null && "v".equals(toolContext.getContext().get("k")));
                observed.set(TraceContextHolder.get());
                return "ok";
            }
        };
        AgentLoopStats stats = new AgentLoopStats();
        TraceContextToolCallback callback = new TraceContextToolCallback(delegate, PARENT, stats);

        String result = callback.call("{}", new ToolContext(Map.of("k", "v")));

        assertThat(result).isEqualTo("ok");
        assertThat(sawToolContext.get()).isTrue();
        assertThat(observed.get()).isEqualTo(PARENT);
        assertThat(stats.toolCalls()).isEqualTo(1);
        assertThat(TraceContextHolder.current()).isEmpty();
    }
}
