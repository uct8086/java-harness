package uct8086.ai.core.engine;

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
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.common.model.ConversationState.SlotValue;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.conversation.QueryRewriteResult;
import uct8086.ai.core.conversation.QueryRewriteService;
import uct8086.ai.core.conversation.understanding.UnderstandingResult;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.core.permission.PermissionChecker;
import uct8086.ai.core.prompt.PromptAssembler;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.core.tool.ToolExecutionService;
import uct8086.ai.core.tool.ToolRegistry;
import uct8086.ai.mcp.service.McpConnectionManager;
import uct8086.ai.memory.context.MemoryContext;
import uct8086.ai.memory.context.MemoryContextBuilder;
import uct8086.ai.memory.service.MemoryVectorService;
import uct8086.ai.metrics.ChatMetrics;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.rag.context.RagContext;
import uct8086.ai.rag.context.RagContextBuilder;
import uct8086.ai.skills.service.SkillRegistry;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies AgentEngine wiring of the understanding layer: memory/RAG retrieval use
 * {@code retrievalQuery}, the model prompt uses {@code resolvedQuery}, the raw user
 * message is persisted unchanged, and {@code query_rewrite} trace attributes expose the
 * new understanding fields (sync and stream paths).
 */
class AgentEngineConversationTest {

    private HarnessProperties properties;
    private ChatModel chatModel;
    private ToolRegistry toolRegistry;
    private SessionManager sessionManager;
    private PermissionChecker permissionChecker;
    private McpConnectionManager mcpConnectionManager;
    private QueryRewriteService queryRewriteService;
    private MemoryContextBuilder memoryContextBuilder;
    private RagContextBuilder ragContextBuilder;
    private TraceRecorder traceRecorder;
    private AgentEngine engine;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        properties.setSystemPrompt("BASE PROMPT");
        properties.getSkills().setEnabled(false);
        chatModel = mock(ChatModel.class);
        toolRegistry = mock(ToolRegistry.class);
        sessionManager = mock(SessionManager.class);
        permissionChecker = mock(PermissionChecker.class);
        mcpConnectionManager = mock(McpConnectionManager.class);
        queryRewriteService = mock(QueryRewriteService.class);
        memoryContextBuilder = mock(MemoryContextBuilder.class);
        ragContextBuilder = mock(RagContextBuilder.class);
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
                mock(ChatMetrics.class),
                mock(SkillRegistry.class),
                mock(MemoryVectorService.class),
                queryRewriteService);
        ReflectionTestUtils.setField(engine, "memoryContextBuilder", memoryContextBuilder);
        ReflectionTestUtils.setField(engine, "ragContextBuilder", ragContextBuilder);
        ReflectionTestUtils.setField(engine, "traceRecorder", traceRecorder);
        when(sessionManager.getSession(7L, "s1")).thenReturn(Optional.of(
                new SessionManager.ConversationSession("s1", "session",
                        Instant.parse("2026-01-02T03:04:05Z"),
                        Instant.parse("2026-01-02T03:04:05Z"), 0)));
        when(sessionManager.getMessages(7L, "s1")).thenReturn(List.of());
        when(permissionChecker.getMode()).thenReturn(PermissionMode.DEFAULT);
        when(toolRegistry.getAll()).thenReturn(List.of());
        when(mcpConnectionManager.getToolCallbacks(7L)).thenReturn(List.of());
        when(chatModel.getOptions()).thenReturn(OpenAiChatOptions.builder().build());
    }

    private static ConversationState stateWithSlots() {
        return new ConversationState(
                ConversationState.CURRENT_SCHEMA_VERSION,
                "leave",
                "query_days",
                Map.of("subject", new SlotValue("星巴克", "inherited"),
                        "asked", new SlotValue("爱心假", "user")),
                List.of(),
                null,
                Instant.parse("2026-01-02T03:04:05Z"));
    }

    private static QueryRewriteResult llmRewrite() {
        return new QueryRewriteResult(
                "爱心假呢",
                "星巴克 爱心假呢",
                stateWithSlots(),
                true,
                UnderstandingResult.Source.LLM,
                0.92,
                false,
                null,
                "fast-model");
    }

    private void stubRetrievalStores(String retrievalQuery) {
        when(memoryContextBuilder.build(7L, retrievalQuery)).thenReturn(MemoryContext.empty());
        when(ragContextBuilder.build(7L, retrievalQuery)).thenReturn(RagContext.empty());
    }

    @Test
    void syncUsesRetrievalQueryForMemoryAndRagAndResolvedQueryForPromptButKeepsRawMessage() {
        when(queryRewriteService.rewriteAndPersist(7L, "s1", "爱心假呢？")).thenReturn(llmRewrite());
        stubRetrievalStores("星巴克 爱心假呢");
        when(chatModel.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage("answer")))));

        AgentLoopResult result = engine.execute(7L, "爱心假呢？", "s1");

        assertThat(result.success()).isTrue();
        verify(memoryContextBuilder).build(7L, "星巴克 爱心假呢");
        verify(memoryContextBuilder, never()).build(7L, "爱心假呢");
        verify(ragContextBuilder).build(7L, "星巴克 爱心假呢");
        verify(ragContextBuilder, never()).build(7L, "爱心假呢");
        verify(sessionManager).addMessage(7L, "s1", AgentMessage.user("爱心假呢？"));

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        assertThat(promptCaptor.getValue().getUserMessage().getText()).isEqualTo("爱心假呢");
    }

    @Test
    void streamUsesRetrievalQueryForMemoryAndRagAndResolvedQueryForPrompt() throws Exception {
        when(queryRewriteService.rewriteAndPersist(7L, "s1", "爱心假呢？")).thenReturn(llmRewrite());
        stubRetrievalStores("星巴克 爱心假呢");
        when(chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(
                new ChatResponse(List.of(new Generation(new AssistantMessage("streamed"))))));
        CountDownLatch done = new CountDownLatch(1);
        SseEmitter emitter = new SseEmitter() {
            @Override
            public void send(SseEventBuilder builder) {
                // drain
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

        engine.executeStream(7L, "爱心假呢？", "s1", emitter);

        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        verify(memoryContextBuilder).build(7L, "星巴克 爱心假呢");
        verify(memoryContextBuilder, never()).build(7L, "爱心假呢");
        verify(ragContextBuilder).build(7L, "星巴克 爱心假呢");
        verify(ragContextBuilder, never()).build(7L, "爱心假呢");
        verify(sessionManager).addMessage(7L, "s1", AgentMessage.user("爱心假呢？"));

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).stream(promptCaptor.capture());
        assertThat(promptCaptor.getValue().getUserMessage().getText()).isEqualTo("爱心假呢");
    }

    @Test
    void blankRetrievalQueryFallsBackToResolvedQuery() {
        QueryRewriteResult fallback = new QueryRewriteResult(
                "星巴克爱心假有几天",
                "   ",
                stateWithSlots(),
                false,
                UnderstandingResult.Source.PASSTHROUGH,
                0.0,
                true,
                "llm_timeout",
                null);
        when(queryRewriteService.rewriteAndPersist(7L, "s1", "star query")).thenReturn(fallback);
        stubRetrievalStores("星巴克爱心假有几天");
        when(chatModel.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage("answer")))));

        engine.execute(7L, "star query", "s1");

        verify(memoryContextBuilder).build(7L, "星巴克爱心假有几天");
        verify(ragContextBuilder).build(7L, "星巴克爱心假有几天");
    }

    @Test
    void queryRewriteTraceAttributesExposeUnderstandingFields() {
        QueryRewriteResult passthrough = new QueryRewriteResult(
                "爱心假呢",
                "星巴克 爱心假呢",
                stateWithSlots(),
                false,
                UnderstandingResult.Source.PASSTHROUGH,
                0.0,
                true,
                "llm_timeout",
                null);
        when(queryRewriteService.rewriteAndPersist(7L, "s1", "爱心假呢？")).thenReturn(passthrough);
        stubRetrievalStores("星巴克 爱心假呢");
        when(chatModel.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage("answer")))));

        engine.execute(7L, "爱心假呢？", "s1");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("query_rewrite"), eq("rewrite"), eq("ok"),
                anyLong(), captor.capture());
        Map<String, Object> attrs = captor.getValue();
        assertThat(attrs)
                .containsEntry("rawQuery", "爱心假呢？")
                .containsEntry("resolvedQuery", "爱心假呢")
                .containsEntry("retrievalQuery", "星巴克 爱心假呢")
                .containsEntry("rewritten", false)
                .containsEntry("needsClarify", false)
                .containsEntry("source", "PASSTHROUGH")
                .containsEntry("model", null)
                .containsEntry("confidence", 0.0)
                .containsEntry("degraded", true)
                .containsEntry("errorReason", "llm_timeout");
        assertThat(attrs.get("elapsedMs")).isInstanceOf(Number.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> slots = (Map<String, Object>) attrs.get("slots");
        assertThat(slots)
                .containsEntry("subject", "星巴克")
                .containsEntry("asked", "爱心假");
        // PASSTHROUGH never clarifies, so the model still runs.
        verify(chatModel).call(any(Prompt.class));
        verify(memoryContextBuilder).build(7L, "星巴克 爱心假呢");
    }
}
