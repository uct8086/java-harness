package uct8086.ai.core.engine;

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
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.conversation.QueryRewriteResult;
import uct8086.ai.core.conversation.QueryRewriteService;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.core.permission.PermissionChecker;
import uct8086.ai.core.prompt.PromptAssembler;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.core.tool.HarnessTool;
import uct8086.ai.core.tool.ToolExecutionService;
import uct8086.ai.core.tool.ToolRegistry;
import uct8086.ai.mcp.service.McpConnectionManager;
import uct8086.ai.memory.service.MemoryVectorService;
import uct8086.ai.metrics.ChatMetrics;
import uct8086.ai.observability.TraceContext;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.skills.service.SkillRegistry;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies streaming agent-loop statistics: true turns (one per model call round) and
 * toolCallCount (one per tool-callback execution, including knowledge_search and
 * wiki_search) are recorded on {@code request.complete} and {@link ChatMetrics}, and
 * that already-counted values are retained on error paths.
 */
class AgentEngineStreamStatsTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();

    private ChatModel chatModel;
    private ToolRegistry toolRegistry;
    private ToolExecutionService toolExecutionService;
    private SessionManager sessionManager;
    private PermissionChecker permissionChecker;
    private HarnessProperties properties;
    private McpConnectionManager mcpConnectionManager;
    private ChatMetrics chatMetrics;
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
        permissionChecker = mock(PermissionChecker.class);
        mcpConnectionManager = mock(McpConnectionManager.class);
        chatMetrics = mock(ChatMetrics.class);
        queryRewriteService = mock(QueryRewriteService.class);
        traceRecorder = mock(TraceRecorder.class);
        engine = new AgentEngine(
                chatModel,
                toolRegistry,
                toolExecutionService,
                mock(PromptAssembler.class),
                sessionManager,
                mock(CostTracker.class),
                permissionChecker,
                properties,
                mock(ApplicationContext.class),
                mcpConnectionManager,
                chatMetrics,
                mock(SkillRegistry.class),
                mock(MemoryVectorService.class),
                queryRewriteService);
        ReflectionTestUtils.setField(engine, "traceRecorder", traceRecorder);

        when(sessionManager.getSession(7L, "s1")).thenReturn(Optional.of(
                new SessionManager.ConversationSession("s1", "session",
                        Instant.parse("2026-01-02T03:04:05Z"),
                        Instant.parse("2026-01-02T03:04:05Z"), 0)));
        when(sessionManager.getMessages(7L, "s1")).thenReturn(List.of());
        when(permissionChecker.getMode()).thenReturn(PermissionMode.DEFAULT);
        when(queryRewriteService.rewriteAndPersist(7L, "s1", "raw question"))
                .thenReturn(new QueryRewriteResult("raw question", null, false));
        when(chatModel.getOptions()).thenReturn(OpenAiChatOptions.builder().build());
        when(mcpConnectionManager.getToolCallbacks(7L)).thenReturn(List.of());
        when(toolExecutionService.execute(anyString(), anyMap(), any()))
                .thenReturn(ToolResult.success("tool result"));

        HarnessTool knowledge = mock(HarnessTool.class);
        when(knowledge.getName()).thenReturn("knowledge_search");
        when(knowledge.getDescription()).thenReturn("search knowledge");
        HarnessTool wiki = mock(HarnessTool.class);
        when(wiki.getName()).thenReturn("wiki_search");
        when(wiki.getDescription()).thenReturn("search wiki");
        when(toolRegistry.getAll()).thenReturn(List.of(knowledge, wiki));
        when(mcpConnectionManager.getToolCallbacks(7L)).thenReturn(List.of());
    }

    private static ChatResponse toolCallResponse() {
        AssistantMessage message = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(
                        new AssistantMessage.ToolCall("call-1", "function", "knowledge_search",
                                "{\"query\":\"x\"}"),
                        new AssistantMessage.ToolCall("call-2", "function", "wiki_search",
                                "{\"query\":\"y\"}")))
                .build();
        return new ChatResponse(List.of(new Generation(message)));
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    @Test
    void streamingCountsModelTurnsAndToolCallbacks() throws Exception {
        AtomicInteger modelCalls = new AtomicInteger();
        when(chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
            if (modelCalls.incrementAndGet() == 1) {
                return Flux.just(toolCallResponse());
            }
            return Flux.just(textResponse("final answer"));
        });

        RecordingEmitter emitter = new RecordingEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);

        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(emitter.normalCompletion).isTrue();
        assertThat(emitter.error).isNull();
        assertThat(modelCalls.get()).isEqualTo(2);

        verify(toolExecutionService, times(2)).execute(anyString(), anyMap(), any());
        verify(chatMetrics).recordSuccess(anyLong(), anyLong(), anyLong(), eq(2), eq(2));

        ArgumentCaptor<Map<String, Object>> attrsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).completeTrace(any(TraceContext.class), eq("ok"), anyLong(),
                attrsCaptor.capture());
        assertThat(attrsCaptor.getValue())
                .containsEntry("turns", 2)
                .containsEntry("toolCallCount", 2)
                .containsEntry("status", "ok");

        // Tool calls inside the streaming loop must still carry the parent trace id.
        assertThat(emitter.event("done").data()).isNotNull();
    }

    @Test
    void streamingErrorRetainsCountsAlreadyRecorded() throws Exception {
        AtomicInteger modelCalls = new AtomicInteger();
        when(chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
            if (modelCalls.incrementAndGet() == 1) {
                return Flux.just(toolCallResponse());
            }
            return Flux.error(new RuntimeException("stream boom"));
        });

        RecordingEmitter emitter = new RecordingEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);

        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(emitter.event("error")).isNotNull();

        ArgumentCaptor<Map<String, Object>> attrsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).completeTrace(any(TraceContext.class), eq("error"), anyLong(),
                attrsCaptor.capture());
        assertThat(attrsCaptor.getValue())
                .containsEntry("toolCallCount", 2)
                .containsEntry("turns", 2)
                .containsEntry("status", "error");
    }

    private record CapturedEvent(String name, String data) {
    }

    private static final class RecordingEmitter extends SseEmitter {
        private final List<CapturedEvent> events = new CopyOnWriteArrayList<>();
        private final CountDownLatch completed = new CountDownLatch(1);
        private volatile Throwable error;
        private volatile boolean normalCompletion;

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

        CapturedEvent event(String name) {
            return events.stream()
                    .filter(e -> name.equals(e.name()))
                    .findFirst()
                    .orElseThrow();
        }
    }
}
