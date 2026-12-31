package uct8086.ai.core.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.context.ApplicationContext;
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
import uct8086.ai.observability.TraceContextHolder;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.rag.context.RagCitation;
import uct8086.ai.rag.context.RagContext;
import uct8086.ai.rag.context.RagContextBuilder;
import uct8086.ai.rag.context.RagEnrichment;
import uct8086.ai.skills.service.SkillRegistry;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies AgentEngine RAG enrichment now delegates to RagContextBuilder with the
 * resolved query and degrades to the original prompt when empty/unavailable/failing.
 */
class AgentEngineRagTest {

    private HarnessProperties properties;
    private SessionManager sessionManager;
    private PermissionChecker permissionChecker;
    private QueryRewriteService queryRewriteService;
    private ChatModel chatModel;
    private ToolRegistry toolRegistry;
    private McpConnectionManager mcpConnectionManager;
    private AgentEngine engine;
    private RagContextBuilder ragContextBuilder;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        properties.setSystemPrompt("BASE PROMPT");
        properties.getSkills().setEnabled(false);
        chatModel = mock(ChatModel.class);
        toolRegistry = mock(ToolRegistry.class);
        sessionManager = mock(SessionManager.class);
        permissionChecker = mock(PermissionChecker.class);
        queryRewriteService = mock(QueryRewriteService.class);
        mcpConnectionManager = mock(McpConnectionManager.class);
        ragContextBuilder = mock(RagContextBuilder.class);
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
    }

    private static RagContext context() {
        return new RagContext(
                "## Relevant Documents\nSAFE\n[1] Doc / score: 0.5000\ncontent",
                List.of(new RagCitation(1, "c1", "d1", "Doc", null, null, 0.5)),
                List.of("c1"),
                50,
                "classic",
                "hybrid");
    }

    private RagEnrichment enrich(Long userId, String prompt, String query) {
        return ReflectionTestUtils.invokeMethod(engine, "enrichWithRag", userId, prompt, query);
    }

    @Test
    void enrichWithRagAppendsBuilderContextAndKeepsCitations() {
        ReflectionTestUtils.setField(engine, "ragContextBuilder", ragContextBuilder);
        when(ragContextBuilder.build(7L, "resolved query")).thenReturn(context());

        RagEnrichment enriched = enrich(7L, "BASE PROMPT", "resolved query");

        assertThat(enriched.prompt()).isEqualTo("BASE PROMPT\n\n" + context().text());
        assertThat(enriched.citations()).containsExactlyElementsOf(context().citations());
        verify(ragContextBuilder).build(7L, "resolved query");
    }

    @Test
    void emptyOrNullContextReturnsOriginalPromptWithEmptyCitations() {
        ReflectionTestUtils.setField(engine, "ragContextBuilder", ragContextBuilder);
        when(ragContextBuilder.build(7L, "empty query")).thenReturn(RagContext.empty());
        when(ragContextBuilder.build(7L, "null query")).thenReturn(null);

        assertThat(enrich(7L, "BASE PROMPT", "empty query"))
                .satisfies(r -> {
                    assertThat(r.prompt()).isEqualTo("BASE PROMPT");
                    assertThat(r.citations()).isEmpty();
                });
        assertThat(enrich(7L, "BASE PROMPT", "null query").citations()).isEmpty();
        assertThat(enrich(7L, "BASE PROMPT", "  ").citations()).isEmpty();
    }

    @Test
    void builderFailureDegradesToOriginalPromptWithEmptyCitations() {
        ReflectionTestUtils.setField(engine, "ragContextBuilder", ragContextBuilder);
        when(ragContextBuilder.build(7L, "boom")).thenThrow(new RuntimeException("knowledge down"));

        RagEnrichment enriched = enrich(7L, "BASE PROMPT", "boom");

        assertThat(enriched.prompt()).isEqualTo("BASE PROMPT");
        assertThat(enriched.citations()).isEmpty();
    }

    @Test
    void missingBuilderReturnsOriginalPromptWithEmptyCitations() {
        RagEnrichment enriched = enrich(7L, "BASE PROMPT", "query");
        assertThat(enriched.prompt()).isEqualTo("BASE PROMPT");
        assertThat(enriched.citations()).isEmpty();
    }

    private void stubSuccessfulTurn() {
        ReflectionTestUtils.setField(engine, "ragContextBuilder", ragContextBuilder);
        when(sessionManager.getSession(7L, "s1")).thenReturn(Optional.of(
                new SessionManager.ConversationSession("s1", "session",
                        Instant.parse("2026-01-02T03:04:05Z"),
                        Instant.parse("2026-01-02T03:04:05Z"), 0)));
        when(permissionChecker.getMode()).thenReturn(PermissionMode.DEFAULT);
        when(queryRewriteService.rewriteAndPersist(7L, "s1", "raw question"))
                .thenReturn(new QueryRewriteResult("resolved question", null, true));
        when(ragContextBuilder.build(7L, "resolved question")).thenReturn(context());
        when(toolRegistry.getAll()).thenReturn(List.of());
        when(mcpConnectionManager.getToolCallbacks(7L)).thenReturn(List.of());
        when(sessionManager.getMessages(7L, "s1")).thenReturn(List.of());
        when(chatModel.getOptions()).thenReturn(OpenAiChatOptions.builder().build());
    }

    @Test
    void syncSuccessReturnsTurnCitations() {
        stubSuccessfulTurn();
        ChatResponse response = new ChatResponse(List.of(new Generation(new AssistantMessage("answer"))));
        when(chatModel.call(any(org.springframework.ai.chat.prompt.Prompt.class))).thenReturn(response);

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isTrue();
        assertThat(result.response()).isEqualTo("answer");
        assertThat(result.citations()).containsExactlyElementsOf(context().citations());
        assertThat(result.citations().get(0).documentId()).isEqualTo("d1");
        assertThat(result.citations().get(0).citationIndex()).isEqualTo(1);
    }

    @Test
    void syncFailureCarriesCitationsAlreadyBuilt() {
        stubSuccessfulTurn();
        when(chatModel.call(any(org.springframework.ai.chat.prompt.Prompt.class)))
                .thenThrow(new RuntimeException("model down"));

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isFalse();
        assertThat(result.citations()).containsExactlyElementsOf(context().citations());
    }

    @Test
    void syncWithoutRagReturnsEmptyCitations() {
        when(sessionManager.getSession(7L, "s1")).thenReturn(Optional.of(
                new SessionManager.ConversationSession("s1", "session",
                        Instant.parse("2026-01-02T03:04:05Z"),
                        Instant.parse("2026-01-02T03:04:05Z"), 0)));
        when(permissionChecker.getMode()).thenReturn(PermissionMode.DEFAULT);
        when(queryRewriteService.rewriteAndPersist(7L, "s1", "raw question"))
                .thenReturn(new QueryRewriteResult("resolved question", null, true));
        when(toolRegistry.getAll()).thenReturn(List.of());
        when(mcpConnectionManager.getToolCallbacks(7L)).thenReturn(List.of());
        when(sessionManager.getMessages(7L, "s1")).thenReturn(List.of());
        when(chatModel.call(any(org.springframework.ai.chat.prompt.Prompt.class)))
                .thenThrow(new RuntimeException("model down"));
        when(chatModel.getOptions()).thenReturn(OpenAiChatOptions.builder().build());

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isFalse();
        assertThat(result.citations()).isEmpty();
    }

    @Test
    void streamDonePayloadIncludesCitations() throws Exception {
        stubSuccessfulTurn();
        ChatResponse response = new ChatResponse(List.of(new Generation(new AssistantMessage("streamed"))));
        when(chatModel.stream(any(org.springframework.ai.chat.prompt.Prompt.class)))
                .thenReturn(Flux.just(response));
        RecordingEmitter emitter = new RecordingEmitter();

        engine.executeStream(7L, "raw question", "s1", emitter);

        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(emitter.normalCompletion).isTrue();
        assertThat(emitter.error).isNull();
        ObjectMapper mapper = JsonMapper.builder().findAndAddModules().build();
        JsonNode doneJson = mapper.readTree(emitter.event("done").data());
        assertThat(doneJson.get("sessionId").asText()).isEqualTo("s1");
        assertThat(doneJson.get("citations").isArray()).isTrue();
        assertThat(doneJson.get("citations").size()).isEqualTo(1);
        assertThat(doneJson.get("citations").get(0).get("documentId").asText()).isEqualTo("d1");
        assertThat(doneJson.get("citations").get(0).get("citationIndex").asInt()).isEqualTo(1);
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
                        ObjectMapper mapper = JsonMapper.builder().findAndAddModules().build();
                        data = mapper.writeValueAsString(value);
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

    @Test
    void syncExecutionPassesResolvedQueryToRagBuilder() {
        ReflectionTestUtils.setField(engine, "ragContextBuilder", ragContextBuilder);
        when(sessionManager.getSession(7L, "s1")).thenReturn(Optional.of(
                new SessionManager.ConversationSession("s1", "session",
                        Instant.parse("2026-01-02T03:04:05Z"),
                        Instant.parse("2026-01-02T03:04:05Z"), 0)));
        when(permissionChecker.getMode()).thenReturn(PermissionMode.DEFAULT);
        when(queryRewriteService.rewriteAndPersist(7L, "s1", "raw question"))
                .thenReturn(new QueryRewriteResult("resolved question", null, true));
        when(ragContextBuilder.build(7L, "resolved question")).thenReturn(context());
        when(toolRegistry.getAll()).thenReturn(List.of());
        when(mcpConnectionManager.getToolCallbacks(7L)).thenReturn(List.of());
        when(sessionManager.getMessages(7L, "s1")).thenReturn(List.of());
        when(chatModel.call(any(org.springframework.ai.chat.prompt.Prompt.class)))
                .thenThrow(new RuntimeException("model down"));
        when(chatModel.getOptions()).thenReturn(OpenAiChatOptions.builder().build());

        engine.execute(7L, "raw question", "s1");

        verify(ragContextBuilder).build(7L, "resolved question");
        verify(ragContextBuilder, never()).build(7L, "raw question");
    }

    @Test
    void syncExecutionRecordsTraceEventsOnModelFailure() {
        ReflectionTestUtils.setField(engine, "ragContextBuilder", ragContextBuilder);
        TraceRecorder traceRecorder = mock(TraceRecorder.class);
        ReflectionTestUtils.setField(engine, "traceRecorder", traceRecorder);
        when(sessionManager.getSession(7L, "s1")).thenReturn(Optional.of(
                new SessionManager.ConversationSession("s1", "session",
                        Instant.parse("2026-01-02T03:04:05Z"),
                        Instant.parse("2026-01-02T03:04:05Z"), 0)));
        when(permissionChecker.getMode()).thenReturn(PermissionMode.DEFAULT);
        when(queryRewriteService.rewriteAndPersist(7L, "s1", "raw question"))
                .thenReturn(new QueryRewriteResult("resolved question", null, true));
        when(ragContextBuilder.build(7L, "resolved question")).thenReturn(context());
        when(toolRegistry.getAll()).thenReturn(List.of());
        when(mcpConnectionManager.getToolCallbacks(7L)).thenReturn(List.of());
        when(sessionManager.getMessages(7L, "s1")).thenReturn(List.of());
        when(chatModel.call(any(org.springframework.ai.chat.prompt.Prompt.class)))
                .thenThrow(new RuntimeException("model down"));
        when(chatModel.getOptions()).thenReturn(OpenAiChatOptions.builder().build());

        engine.execute(7L, "raw question", "s1");

        verify(traceRecorder).record(eq("request.start"), org.mockito.ArgumentMatchers.anyString(),
                eq("ok"), anyLong(), anyMap());
        verify(traceRecorder).record(eq("query_rewrite"), org.mockito.ArgumentMatchers.anyString(),
                eq("ok"), anyLong(), anyMap());
        verify(traceRecorder).record(eq("skill_route"), org.mockito.ArgumentMatchers.anyString(),
                eq("skipped"), anyLong(), anyMap());
        verify(traceRecorder).record(eq("memory_retrieve"), org.mockito.ArgumentMatchers.anyString(),
                eq("skipped"), anyLong(), anyMap());
        verify(traceRecorder).record(any(TraceContext.class), eq("llm_call"),
                org.mockito.ArgumentMatchers.anyString(), eq("error"), anyLong(), anyMap());
        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<java.util.Map<String, Object>> attrsCaptor =
                org.mockito.ArgumentCaptor.forClass(java.util.Map.class);
        verify(traceRecorder).completeTrace(any(TraceContext.class), eq("error"), anyLong(),
                attrsCaptor.capture());
        assertThat(attrsCaptor.getValue())
                .containsEntry("rawQuery", "raw question")
                .containsEntry("resolvedQuery", "resolved question")
                .containsEntry("status", "error")
                .containsEntry("error", "model down");
        assertThat(TraceContextHolder.current()).isEmpty();
    }
}
