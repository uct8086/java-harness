package uct8086.ai.core.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.conversation.QueryRewriteResult;
import uct8086.ai.core.conversation.QueryRewriteService;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.core.permission.PermissionChecker;
import uct8086.ai.core.prompt.PromptAssembler;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.core.tool.ToolExecutionService;
import uct8086.ai.core.tool.ToolRegistry;
import uct8086.ai.mcp.service.McpConnectionManager;
import uct8086.ai.memory.service.MemoryVectorService;
import uct8086.ai.metrics.ChatMetrics;
import uct8086.ai.observability.TraceContext;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.rag.context.RagContext;
import uct8086.ai.rag.context.RagContextBuilder;
import uct8086.ai.skills.service.SkillRegistry;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Verifies true backend cancellation of streaming runs: the Reactor subscription is
 * disposed, no further tokens/done are emitted, partial text is persisted exactly once,
 * trace/cost are recorded once, the registry is cleaned and user isolation holds.
 */
class AgentEngineStreamCancelTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();

    private ChatModel chatModel;
    private ToolRegistry toolRegistry;
    private ToolExecutionService toolExecutionService;
    private SessionManager sessionManager;
    private CostTracker costTracker;
    private PermissionChecker permissionChecker;
    private HarnessProperties properties;
    private ApplicationContext applicationContext;
    private McpConnectionManager mcpConnectionManager;
    private ChatMetrics chatMetrics;
    private SkillRegistry skillRegistry;
    private MemoryVectorService memoryVectorService;
    private QueryRewriteService queryRewriteService;
    private TraceRecorder traceRecorder;
    private AgentEngine engine;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        properties.getSkills().setEnabled(false);
        properties.setSystemPrompt("BASE PROMPT");
        chatModel = mock(ChatModel.class);
        toolRegistry = mock(ToolRegistry.class);
        toolExecutionService = mock(ToolExecutionService.class);
        sessionManager = mock(SessionManager.class);
        costTracker = mock(CostTracker.class);
        permissionChecker = mock(PermissionChecker.class);
        applicationContext = mock(ApplicationContext.class);
        mcpConnectionManager = mock(McpConnectionManager.class);
        chatMetrics = mock(ChatMetrics.class);
        skillRegistry = mock(SkillRegistry.class);
        memoryVectorService = mock(MemoryVectorService.class);
        queryRewriteService = mock(QueryRewriteService.class);
        traceRecorder = mock(TraceRecorder.class);
        engine = new AgentEngine(
                chatModel,
                toolRegistry,
                toolExecutionService,
                mock(PromptAssembler.class),
                sessionManager,
                costTracker,
                permissionChecker,
                properties,
                applicationContext,
                mcpConnectionManager,
                chatMetrics,
                skillRegistry,
                memoryVectorService,
                queryRewriteService);
        ReflectionTestUtils.setField(engine, "traceRecorder", traceRecorder);

        when(sessionManager.getSession(7L, "s1")).thenReturn(Optional.of(session("s1")));
        when(sessionManager.getSession(8L, "s1")).thenReturn(Optional.of(session("s1")));
        when(sessionManager.getMessages(7L, "s1")).thenReturn(List.of());
        when(permissionChecker.getMode()).thenReturn(PermissionMode.DEFAULT);
        when(queryRewriteService.rewriteAndPersist(7L, "s1", "raw question"))
                .thenReturn(new QueryRewriteResult("raw question", null, false));
        when(chatModel.getOptions()).thenReturn(OpenAiChatOptions.builder().build());
        when(toolRegistry.getAll()).thenReturn(List.of());
        when(mcpConnectionManager.getToolCallbacks(7L)).thenReturn(List.of());
    }

    private static SessionManager.ConversationSession session(String id) {
        return new SessionManager.ConversationSession(id, "session",
                Instant.parse("2026-01-02T03:04:05Z"),
                Instant.parse("2026-01-02T03:04:05Z"), 0);
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static void await(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).as("condition within %dms", timeoutMs).isTrue();
    }

    private static int activeRunCount(AgentEngine engine) {
        @SuppressWarnings("unchecked")
        Map<String, ?> map = (Map<String, ?>) ReflectionTestUtils.getField(engine, "activeRuns");
        return map != null ? map.size() : 0;
    }

    @Test
    void cancelMidStreamDisposesUpstreamAndPersistsPartialOnce() throws Exception {
        AtomicBoolean upstreamCancelled = new AtomicBoolean(false);
        CountDownLatch subscribed = new CountDownLatch(1);
        Sinks.Many<ChatResponse> sink = Sinks.many().unicast().onBackpressureBuffer();
        when(chatModel.stream(any(Prompt.class))).thenReturn(
                sink.asFlux()
                        .doOnSubscribe(s -> subscribed.countDown())
                        .doOnCancel(() -> upstreamCancelled.set(true)));

        RecordingEmitter emitter = new RecordingEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);

        assertThat(subscribed.await(5, TimeUnit.SECONDS)).isTrue();
        await(() -> emitter.events.stream().anyMatch(e -> "session".equals(e.name())), 2000);
        await(() -> activeRunCount(engine) == 1, 2000);

        assertThat(sink.tryEmitNext(textResponse("Hello ")).isSuccess()).isTrue();
        await(() -> emitter.events.stream().anyMatch(e -> "token".equals(e.name())), 2000);

        assertThat(engine.cancelStream(7L, "s1")).isTrue();
        emitter.await(5, TimeUnit.SECONDS);

        await(upstreamCancelled::get, 2000);
        // Late upstream emission must not produce any further event.
        sink.tryEmitNext(textResponse("late"));
        sink.tryEmitComplete();

        assertThat(emitter.normalCompletion).isTrue();
        assertThat(emitter.error).isNull();
        assertThat(emitter.names()).contains("session", "token", "cancelled").doesNotContain("done");
        JsonNode cancelledJson = MAPPER.readTree(emitter.event("cancelled").data());
        assertThat(cancelledJson.get("sessionId").asText()).isEqualTo("s1");
        assertThat(cancelledJson.get("cancelled").asBoolean()).isTrue();
        assertThat(upstreamCancelled).isTrue();

        // Partial answer saved exactly once; no complete answer saved.
        verify(sessionManager, times(1)).addMessage(7L, "s1", AgentMessage.user("raw question"));
        verify(sessionManager, times(1)).addMessage(7L, "s1", AgentMessage.assistant("Hello "));
        verify(sessionManager, times(2)).addMessage(anyLong(), anyString(), any(AgentMessage.class));

        verify(costTracker, times(1)).record(eq(7L), eq("s1"), any(TokenUsage.class));
        verify(chatMetrics, never()).recordSuccess(anyLong(), anyLong(), anyLong(), anyInt(), anyInt());

        ArgumentCaptor<Map<String, Object>> llmAttrs = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder, times(1)).record(any(TraceContext.class), eq("llm_call"), eq("chat"),
                eq("error"), anyLong(), llmAttrs.capture());
        assertThat(llmAttrs.getValue())
                .containsEntry("status", "error")
                .containsEntry("error", "cancelled")
                .containsEntry("cancelled", true);

        ArgumentCaptor<Map<String, Object>> completeAttrs = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder, times(1)).completeTrace(any(TraceContext.class), eq("error"), anyLong(),
                completeAttrs.capture());
        assertThat(completeAttrs.getValue())
                .containsEntry("status", "error")
                .containsEntry("error", "cancelled")
                .containsEntry("cancelled", true);

        assertThat(activeRunCount(engine)).isZero();
        assertThat(engine.cancelStream(7L, "s1")).isFalse();
    }

    @Test
    void cancelDuringRagNeverSubscribesToModelAndCleansRegistry() throws Exception {
        CountDownLatch ragEntered = new CountDownLatch(1);
        CountDownLatch releaseRag = new CountDownLatch(1);
        RagContextBuilder rag = mock(RagContextBuilder.class);
        ReflectionTestUtils.setField(engine, "ragContextBuilder", rag);
        when(rag.build(7L, "raw question")).thenAnswer(invocation -> {
            ragEntered.countDown();
            releaseRag.await(5, TimeUnit.SECONDS);
            return RagContext.empty();
        });

        RecordingEmitter emitter = new RecordingEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);
        assertThat(ragEntered.await(5, TimeUnit.SECONDS)).isTrue();
        await(() -> activeRunCount(engine) == 1, 2000);

        assertThat(engine.cancelStream(7L, "s1")).isTrue();
        emitter.await(5, TimeUnit.SECONDS);
        assertThat(emitter.names()).contains("session", "cancelled").doesNotContain("done");
        releaseRag.countDown();
        Thread.sleep(150);

        verify(chatModel, never()).stream(any(Prompt.class));
        verify(chatModel, never()).call(any(Prompt.class));
        // The user turn was already persisted before RAG; no assistant (partial) message is saved.
        verify(sessionManager, times(1)).addMessage(7L, "s1", AgentMessage.user("raw question"));
        verify(sessionManager, times(1)).addMessage(anyLong(), anyString(), any(AgentMessage.class));
        verify(costTracker, never()).record(anyLong(), anyString(), any(TokenUsage.class));
        ArgumentCaptor<Map<String, Object>> completeAttrs = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder, times(1)).completeTrace(any(TraceContext.class), eq("error"), anyLong(),
                completeAttrs.capture());
        assertThat(completeAttrs.getValue())
                .containsEntry("error", "cancelled")
                .containsEntry("cancelled", true);
        assertThat(activeRunCount(engine)).isZero();
        assertThat(engine.cancelStream(7L, "s1")).isFalse();
    }

    @Test
    void cancelDuringQueryRewriteNeverPersistsOrCallsModel() throws Exception {
        CountDownLatch rewriteEntered = new CountDownLatch(1);
        CountDownLatch releaseRewrite = new CountDownLatch(1);
        when(queryRewriteService.rewriteAndPersist(7L, "s1", "raw question")).thenAnswer(invocation -> {
            rewriteEntered.countDown();
            releaseRewrite.await(5, TimeUnit.SECONDS);
            return new QueryRewriteResult("raw question", null, false);
        });

        RecordingEmitter emitter = new RecordingEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);
        assertThat(rewriteEntered.await(5, TimeUnit.SECONDS)).isTrue();
        await(() -> activeRunCount(engine) == 1, 2000);

        assertThat(engine.cancelStream(7L, "s1")).isTrue();
        emitter.await(5, TimeUnit.SECONDS);
        assertThat(emitter.names()).contains("cancelled").doesNotContain("done", "session");
        releaseRewrite.countDown();
        Thread.sleep(150);

        verify(chatModel, never()).stream(any(Prompt.class));
        verify(chatModel, never()).call(any(Prompt.class));
        verify(sessionManager, never()).addMessage(anyLong(), anyString(), any(AgentMessage.class));
        verify(traceRecorder, times(1)).completeTrace(any(TraceContext.class), eq("error"), anyLong(),
                anyMap());
        assertThat(activeRunCount(engine)).isZero();
        assertThat(engine.cancelStream(7L, "s1")).isFalse();
    }

    @Test
    void cancelRejectsWrongUserAndUnknownSessionWithoutTouchingActiveRun() throws Exception {
        AtomicBoolean upstreamCancelled = new AtomicBoolean(false);
        CountDownLatch subscribed = new CountDownLatch(1);
        Sinks.Many<ChatResponse> sink = Sinks.many().unicast().onBackpressureBuffer();
        when(chatModel.stream(any(Prompt.class))).thenReturn(
                sink.asFlux()
                        .doOnSubscribe(s -> subscribed.countDown())
                        .doOnCancel(() -> upstreamCancelled.set(true)));

        RecordingEmitter emitter = new RecordingEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);
        assertThat(subscribed.await(5, TimeUnit.SECONDS)).isTrue();
        await(() -> activeRunCount(engine) == 1, 2000);

        assertThat(engine.cancelStream(8L, "s1")).isFalse();
        assertThat(engine.cancelStream(7L, "does-not-exist")).isFalse();
        assertThat(engine.cancelStream(7L, null)).isFalse();
        assertThat(engine.cancelStream(null, "s1")).isFalse();

        assertThat(upstreamCancelled).isFalse();
        assertThat(emitter.names()).doesNotContain("cancelled");
        assertThat(activeRunCount(engine)).isEqualTo(1);

        // Cleanup: the real owner can still stop the run.
        assertThat(engine.cancelStream(7L, "s1")).isTrue();
        emitter.await(5, TimeUnit.SECONDS);
        await(upstreamCancelled::get, 2000);
        assertThat(activeRunCount(engine)).isZero();
    }

    @Test
    void normalCompletionStillEmitsDoneSavesAssistantAndCleansRegistry() throws Exception {
        when(chatModel.stream(any(Prompt.class))).thenReturn(
                Flux.just(textResponse("final answer")));

        RecordingEmitter emitter = new RecordingEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);
        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(emitter.normalCompletion).isTrue();
        assertThat(emitter.error).isNull();
        assertThat(emitter.names()).contains("session", "token", "done").doesNotContain("cancelled");
        JsonNode doneJson = MAPPER.readTree(emitter.event("done").data());
        assertThat(doneJson.get("sessionId").asText()).isEqualTo("s1");
        assertThat(doneJson.get("totalTokens").asLong()).isPositive();

        verify(sessionManager, times(1)).addMessage(7L, "s1", AgentMessage.user("raw question"));
        verify(sessionManager, times(1)).addMessage(7L, "s1", AgentMessage.assistant("final answer"));
        verify(costTracker, times(1)).record(eq(7L), eq("s1"), any(TokenUsage.class));
        verify(traceRecorder, times(1)).completeTrace(any(TraceContext.class), eq("ok"), anyLong(), anyMap());
        assertThat(activeRunCount(engine)).isZero();
        assertThat(engine.cancelStream(7L, "s1")).isFalse();
        assertThat(emitter.names()).doesNotContain("cancelled");
    }

    @Test
    void failedSendEventIsTreatedAsDisconnectAndCancelsUpstream() throws Exception {
        AtomicBoolean upstreamCancelled = new AtomicBoolean(false);
        CountDownLatch subscribed = new CountDownLatch(1);
        Sinks.Many<ChatResponse> sink = Sinks.many().unicast().onBackpressureBuffer();
        when(chatModel.stream(any(Prompt.class))).thenReturn(
                sink.asFlux()
                        .doOnSubscribe(s -> subscribed.countDown())
                        .doOnCancel(() -> upstreamCancelled.set(true)));

        FailingTokenEmitter emitter = new FailingTokenEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);
        assertThat(subscribed.await(5, TimeUnit.SECONDS)).isTrue();
        await(() -> activeRunCount(engine) == 1, 2000);

        sink.tryEmitNext(textResponse("partial"));
        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();
        await(upstreamCancelled::get, 2000);

        assertThat(emitter.names()).doesNotContain("done");
        assertThat(activeRunCount(engine)).isZero();
        verify(sessionManager, times(1)).addMessage(7L, "s1", AgentMessage.assistant("partial"));
        ArgumentCaptor<Map<String, Object>> completeAttrs = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder, times(1)).completeTrace(any(TraceContext.class), eq("error"), anyLong(),
                completeAttrs.capture());
        assertThat(completeAttrs.getValue()).containsEntry("error", "cancelled");
        assertThat(engine.cancelStream(7L, "s1")).isFalse();
    }

    @Test
    void newStreamForSameSessionSupersedesOldRun() throws Exception {
        AtomicBoolean firstCancelled = new AtomicBoolean(false);
        CountDownLatch firstSubscribed = new CountDownLatch(1);
        Sinks.Many<ChatResponse> firstSink = Sinks.many().unicast().onBackpressureBuffer();
        AtomicBoolean secondCancelled = new AtomicBoolean(false);
        CountDownLatch secondSubscribed = new CountDownLatch(1);
        Sinks.Many<ChatResponse> secondSink = Sinks.many().unicast().onBackpressureBuffer();

        when(chatModel.stream(any(Prompt.class)))
                .thenReturn(firstSink.asFlux()
                        .doOnSubscribe(s -> firstSubscribed.countDown())
                        .doOnCancel(() -> firstCancelled.set(true)))
                .thenReturn(secondSink.asFlux()
                        .doOnSubscribe(s -> secondSubscribed.countDown())
                        .doOnCancel(() -> secondCancelled.set(true)));

        RecordingEmitter firstEmitter = new RecordingEmitter();
        engine.executeStream(7L, "raw question", "s1", firstEmitter);
        assertThat(firstSubscribed.await(5, TimeUnit.SECONDS)).isTrue();
        await(() -> activeRunCount(engine) == 1, 2000);

        RecordingEmitter secondEmitter = new RecordingEmitter();
        engine.executeStream(7L, "raw question", "s1", secondEmitter);

        firstEmitter.await(5, TimeUnit.SECONDS);
        await(firstCancelled::get, 2000);
        assertThat(firstEmitter.names()).contains("cancelled").doesNotContain("done");
        assertThat(secondSubscribed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(firstSubscribed.await(5, TimeUnit.SECONDS)).isTrue();
        await(() -> activeRunCount(engine) == 1, 2000);

        assertThat(engine.cancelStream(7L, "s1")).isTrue();
        secondEmitter.await(5, TimeUnit.SECONDS);
        await(secondCancelled::get, 2000);
        assertThat(secondEmitter.names()).contains("cancelled").doesNotContain("done");
        assertThat(activeRunCount(engine)).isZero();
    }

    @Test
    void syncCancelDuringRagAbortsBeforeModelCallAndCleansRegistry() throws Exception {
        CountDownLatch ragEntered = new CountDownLatch(1);
        CountDownLatch releaseRag = new CountDownLatch(1);
        RagContextBuilder rag = mock(RagContextBuilder.class);
        ReflectionTestUtils.setField(engine, "ragContextBuilder", rag);
        when(rag.build(7L, "raw question")).thenAnswer(invocation -> {
            ragEntered.countDown();
            releaseRag.await(5, TimeUnit.SECONDS);
            return RagContext.empty();
        });

        AtomicReference<AgentLoopResult> resultRef = new AtomicReference<>();
        Thread worker = new Thread(() -> resultRef.set(engine.execute(7L, "raw question", "s1")));
        worker.start();
        assertThat(ragEntered.await(5, TimeUnit.SECONDS)).isTrue();
        await(() -> activeRunCount(engine) == 1, 2000);

        assertThat(engine.cancelStream(7L, "s1")).isTrue();
        releaseRag.countDown();
        worker.join(5000);
        assertThat(worker.isAlive()).isFalse();

        assertThat(resultRef.get()).isNotNull();
        assertThat(resultRef.get().success()).isFalse();
        assertThat(resultRef.get().error()).isEqualTo("已停止生成");
        verify(chatModel, never()).call(any(Prompt.class));
        verify(chatModel, never()).stream(any(Prompt.class));
        verify(sessionManager, times(1)).addMessage(7L, "s1", AgentMessage.user("raw question"));
        verify(sessionManager, times(1)).addMessage(anyLong(), anyString(), any(AgentMessage.class));
        verify(costTracker, never()).record(anyLong(), anyString(), any(TokenUsage.class));
        ArgumentCaptor<Map<String, Object>> completeAttrs = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder, times(1)).completeTrace(any(TraceContext.class), eq("error"), anyLong(),
                completeAttrs.capture());
        assertThat(completeAttrs.getValue())
                .containsEntry("error", "cancelled")
                .containsEntry("cancelled", true);
        assertThat(activeRunCount(engine)).isZero();
        assertThat(engine.cancelStream(7L, "s1")).isFalse();
    }

    @Test
    void syncCancelDuringBlockingModelCallDiscardsResultWithoutSavingOrCharging() throws Exception {
        CountDownLatch callEntered = new CountDownLatch(1);
        CountDownLatch releaseCall = new CountDownLatch(1);
        when(chatModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            callEntered.countDown();
            try {
                releaseCall.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                // Simulate a model call that does not honour interruption immediately.
            }
            return textResponse("full answer");
        });

        AtomicReference<AgentLoopResult> resultRef = new AtomicReference<>();
        Thread worker = new Thread(() -> resultRef.set(engine.execute(7L, "raw question", "s1")));
        worker.start();
        assertThat(callEntered.await(5, TimeUnit.SECONDS)).isTrue();
        await(() -> activeRunCount(engine) == 1, 2000);

        assertThat(engine.cancelStream(7L, "s1")).isTrue();
        releaseCall.countDown();
        worker.join(5000);
        assertThat(worker.isAlive()).isFalse();

        assertThat(resultRef.get()).isNotNull();
        assertThat(resultRef.get().success()).isFalse();
        verify(chatModel, times(1)).call(any(Prompt.class));
        // User turn existed before the model call; the late full answer must be discarded.
        verify(sessionManager, times(1)).addMessage(7L, "s1", AgentMessage.user("raw question"));
        verify(sessionManager, times(1)).addMessage(anyLong(), anyString(), any(AgentMessage.class));
        verify(costTracker, never()).record(anyLong(), anyString(), any(TokenUsage.class));
        ArgumentCaptor<Map<String, Object>> completeAttrs = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder, times(1)).completeTrace(any(TraceContext.class), eq("error"), anyLong(),
                completeAttrs.capture());
        assertThat(completeAttrs.getValue()).containsEntry("error", "cancelled");
        assertThat(activeRunCount(engine)).isZero();
    }

    private record CapturedEvent(String name, String data) {
    }

    private static class RecordingEmitter extends SseEmitter {
        final List<CapturedEvent> events = new CopyOnWriteArrayList<>();
        final CountDownLatch completed = new CountDownLatch(1);
        volatile Throwable error;
        volatile boolean normalCompletion;

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            String name = null;
            String data = null;
            for (ResponseBodyEmitter.DataWithMediaType entry : builder.build()) {
                Object value = entry.getData();
                if (value instanceof String text) {
                    for (String line : text.split("\n")) {
                        if (line.startsWith("event:")) {
                            name = line.substring("event:".length()).trim();
                        } else if (line.startsWith("data:")) {
                            data = line.substring("data:".length());
                        }
                    }
                } else if (value != null) {
                    try {
                        data = MAPPER.writeValueAsString(value);
                    } catch (Exception e) {
                        throw new IOException(e);
                    }
                }
            }
            events.add(new CapturedEvent(name, data));
        }

        @Override
        public void send(Object object) throws IOException {
            events.add(new CapturedEvent(null, String.valueOf(object)));
        }

        @Override
        public void complete() {
            normalCompletion = true;
            completed.countDown();
        }

        @Override
        public void completeWithError(Throwable ex) {
            error = ex;
            completed.countDown();
        }

        boolean await(long timeout, TimeUnit unit) throws InterruptedException {
            return completed.await(timeout, unit);
        }

        List<String> names() {
            return events.stream().map(CapturedEvent::name).toList();
        }

        CapturedEvent event(String name) {
            return events.stream()
                    .filter(e -> name.equals(e.name()))
                    .findFirst()
                    .orElseThrow();
        }
    }

    /** Emitter whose token send fails, simulating a closed client SSE connection. */
    private static final class FailingTokenEmitter extends RecordingEmitter {
        @Override
        public void send(SseEventBuilder builder) throws IOException {
            String name = null;
            for (ResponseBodyEmitter.DataWithMediaType entry : builder.build()) {
                if (entry.getData() instanceof String text) {
                    for (String line : text.split("\n")) {
                        if (line.startsWith("event:")) {
                            name = line.substring("event:".length()).trim();
                        }
                    }
                }
            }
            if ("token".equals(name)) {
                throw new IOException("broken pipe");
            }
            super.send(builder);
        }
    }
}
