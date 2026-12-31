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
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;
import uct8086.ai.common.enums.PermissionMode;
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
import uct8086.ai.skills.service.SkillRegistry;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies {@code llm_call} trace events carry a non-empty model name resolved from the
 * Spring AI configuration on sync, streaming and error paths.
 */
class AgentEngineTraceModelTest {

    private ChatModel chatModel;
    private ToolRegistry toolRegistry;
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
        sessionManager = mock(SessionManager.class);
        permissionChecker = mock(PermissionChecker.class);
        mcpConnectionManager = mock(McpConnectionManager.class);
        chatMetrics = mock(ChatMetrics.class);
        queryRewriteService = mock(QueryRewriteService.class);
        traceRecorder = mock(TraceRecorder.class);
        engine = new AgentEngine(
                chatModel,
                toolRegistry,
                mock(ToolExecutionService.class),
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
        ReflectionTestUtils.setField(engine, "environment",
                new MockEnvironment().withProperty("spring.ai.openai.chat.options.model", "deepseek-v4-pro"));

        when(sessionManager.getSession(7L, "s1")).thenReturn(Optional.of(
                new SessionManager.ConversationSession("s1", "session",
                        Instant.parse("2026-01-02T03:04:05Z"),
                        Instant.parse("2026-01-02T03:04:05Z"), 0)));
        when(sessionManager.getMessages(7L, "s1")).thenReturn(List.of());
        when(permissionChecker.getMode()).thenReturn(PermissionMode.DEFAULT);
        when(queryRewriteService.rewriteAndPersist(7L, "s1", "raw question"))
                .thenReturn(new QueryRewriteResult("raw question", null, false));
        when(toolRegistry.getAll()).thenReturn(List.of());
        when(mcpConnectionManager.getToolCallbacks(7L)).thenReturn(List.of());
        when(chatModel.getOptions()).thenReturn(OpenAiChatOptions.builder().build());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> captureLlmCallAttrs() {
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(any(TraceContext.class), eq("llm_call"), anyString(),
                anyString(), anyLong(), captor.capture());
        return captor.getValue();
    }

    @Test
    void syncSuccessLlmCallModelComesFromSpringAiConfiguration() {
        when(chatModel.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage("answer")))));

        engine.execute(7L, "raw question", "s1");

        Map<String, Object> attrs = captureLlmCallAttrs();
        assertThat(attrs.get("model")).isEqualTo("deepseek-v4-pro");
        assertThat(attrs.get("mode")).isEqualTo("sync");
        assertThat(attrs.get("status")).isEqualTo("ok");
    }

    @Test
    void syncErrorLlmCallStillWritesNonEmptyModel() {
        when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("model down"));

        engine.execute(7L, "raw question", "s1");

        Map<String, Object> attrs = captureLlmCallAttrs();
        assertThat(attrs.get("model")).isEqualTo("deepseek-v4-pro");
        assertThat(attrs.get("status")).isEqualTo("error");
    }

    @Test
    void propertiesModelOverrideTakesPrecedence() {
        properties.setModel("custom-model");

        assertThat(engine.resolveModelName()).isEqualTo("custom-model");
    }

    @Test
    void fallbackModelIsNonBlankWhenNothingConfigured() {
        ReflectionTestUtils.setField(engine, "environment", new MockEnvironment());
        properties.setModel(null);

        String model = engine.resolveModelName();

        assertThat(model).isNotBlank();
    }

    @Test
    void streamLlmCallModelComesFromSpringAiConfiguration() throws Exception {
        when(chatModel.stream(any(Prompt.class))).thenReturn(
                Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("streamed"))))));
        CountDownLatch done = new CountDownLatch(1);
        SseEmitter emitter = new SseEmitter() {
            @Override
            public void send(SseEventBuilder builder) {
                // drain in-memory
            }

            @Override
            public void send(Object object) {
                // drain
            }

            @Override
            public void complete() {
                done.countDown();
            }

            @Override
            public void completeWithError(Throwable ex) {
                done.countDown();
            }
        };

        engine.executeStream(7L, "raw question", "s1", emitter);

        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        Map<String, Object> attrs = captureLlmCallAttrs();
        assertThat(attrs.get("model")).isEqualTo("deepseek-v4-pro");
        assertThat(attrs.get("mode")).isEqualTo("stream");
        assertThat(attrs.get("status")).isEqualTo("ok");
    }
}
