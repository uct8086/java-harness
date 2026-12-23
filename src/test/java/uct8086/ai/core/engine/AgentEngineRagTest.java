package uct8086.ai.core.engine;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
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
import uct8086.ai.mcp.McpConnectionManager;
import uct8086.ai.memory.MemoryVectorService;
import uct8086.ai.metrics.ChatMetrics;
import uct8086.ai.observability.TraceContext;
import uct8086.ai.observability.TraceContextHolder;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.rag.RagCitation;
import uct8086.ai.rag.RagContext;
import uct8086.ai.rag.RagContextBuilder;
import uct8086.ai.skills.SkillRegistry;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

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

    private String enrich(Long userId, String prompt, String query) {
        return ReflectionTestUtils.invokeMethod(engine, "enrichWithRag", userId, prompt, query);
    }

    @Test
    void enrichWithRagAppendsBuilderContext() {
        ReflectionTestUtils.setField(engine, "ragContextBuilder", ragContextBuilder);
        when(ragContextBuilder.build(7L, "resolved query")).thenReturn(context());

        String enriched = enrich(7L, "BASE PROMPT", "resolved query");

        assertThat(enriched).isEqualTo("BASE PROMPT\n\n" + context().text());
        verify(ragContextBuilder).build(7L, "resolved query");
    }

    @Test
    void emptyOrNullContextReturnsOriginalPrompt() {
        ReflectionTestUtils.setField(engine, "ragContextBuilder", ragContextBuilder);
        when(ragContextBuilder.build(7L, "empty query")).thenReturn(RagContext.empty());
        when(ragContextBuilder.build(7L, "null query")).thenReturn(null);

        assertThat(enrich(7L, "BASE PROMPT", "empty query")).isEqualTo("BASE PROMPT");
        assertThat(enrich(7L, "BASE PROMPT", "null query")).isEqualTo("BASE PROMPT");
        assertThat(enrich(7L, "BASE PROMPT", "  ")).isEqualTo("BASE PROMPT");
    }

    @Test
    void builderFailureDegradesToOriginalPrompt() {
        ReflectionTestUtils.setField(engine, "ragContextBuilder", ragContextBuilder);
        when(ragContextBuilder.build(7L, "boom")).thenThrow(new RuntimeException("knowledge down"));

        assertThat(enrich(7L, "BASE PROMPT", "boom")).isEqualTo("BASE PROMPT");
    }

    @Test
    void missingBuilderReturnsOriginalPrompt() {
        assertThat(enrich(7L, "BASE PROMPT", "query")).isEqualTo("BASE PROMPT");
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
