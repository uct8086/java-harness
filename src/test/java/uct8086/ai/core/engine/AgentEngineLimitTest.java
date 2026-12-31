package uct8086.ai.core.engine;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.common.model.ToolExecutionContext;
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
import uct8086.ai.metrics.HarnessObservabilityMetrics;
import uct8086.ai.observability.TraceContext;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.skills.service.SkillRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies the production Agent Loop hard limits end to end: max-turns, max-tool-calls,
 * per-request token budget and per-request cost budget, for both synchronous execute and
 * streaming SSE runs. A limit stops the loop deterministically without executing
 * further tools/model calls, preserves partial text, records usage/cost exactly once,
 * writes trace/metrics and logs {@code [AGENT-LIMIT]} with user/session/limit/type.
 */
class AgentEngineLimitTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();

    private ChatModel chatModel;
    private ToolRegistry toolRegistry;
    private ToolExecutionService toolExecutionService;
    private SessionManager sessionManager;
    private CostTracker costTracker;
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
        properties.setRetryEnabled(false);
        chatModel = mock(ChatModel.class);
        toolRegistry = mock(ToolRegistry.class);
        toolExecutionService = mock(ToolExecutionService.class);
        sessionManager = mock(SessionManager.class);
        costTracker = mock(CostTracker.class);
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
                costTracker,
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
        when(toolRegistry.getAll()).thenReturn(List.of(knowledge));
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static ChatResponse toolCallResponse(String... names) {
        return toolCallWithText("", names);
    }

    private static ChatResponse toolCallWithText(String text, String... names) {
        List<AssistantMessage.ToolCall> calls = new ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            calls.add(new AssistantMessage.ToolCall("call-" + i, "function", names[i],
                    "{\"query\":\"x\"}"));
        }
        AssistantMessage message = AssistantMessage.builder()
                .content(text)
                .toolCalls(calls)
                .build();
        return new ChatResponse(List.of(new Generation(message)));
    }

    private static ChatResponse textResponseWithUsage(String text, int input, int output) {
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .usage(new DefaultUsage(input, output, input + output))
                .build();
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))), metadata);
    }

    private static ChatResponse toolCallResponseWithUsage(int input, int output, String... names) {
        ChatResponse base = toolCallResponse(names);
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .usage(new DefaultUsage(input, output, input + output))
                .build();
        return new ChatResponse(base.getResults(), metadata);
    }

    // ------------------------------------------------------------------ sync

    @Test
    void syncMaxTurnsStopsBeforeToolsAndReturnsFailureWithTrace() {
        properties.setMaxTurns(2);
        when(chatModel.call(any(Prompt.class))).thenReturn(toolCallResponse("knowledge_search"));

        Logger logger = (Logger) LoggerFactory.getLogger(AgentEngine.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        AgentLoopResult result;
        try {
            result = engine.execute(7L, "raw question", "s1");
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(result.success()).isFalse();
        assertThat(result.turns()).isEqualTo(2);
        assertThat(result.error()).contains("max-turns=2");
        verify(chatModel, times(2)).call(any(Prompt.class));
        verify(toolExecutionService, times(1)).execute(anyString(), anyMap(), any());
        verify(costTracker, times(1)).record(eq(7L), eq("s1"), any(TokenUsage.class));
        ArgumentCaptor<Map<String, Object>> attrs = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).completeTrace(any(TraceContext.class), eq("error"), anyLong(),
                attrs.capture());
        assertThat(attrs.getValue())
                .containsEntry("status", "error")
                .containsEntry("limitReached", true)
                .containsEntry("limitType", "MAX_TURNS")
                .containsEntry("limit", 2)
                .containsEntry("turns", 2)
                .containsEntry("toolCallCount", 1);
        assertThat(appender.list)
                .anyMatch(e -> e.getFormattedMessage().contains("[AGENT-LIMIT]")
                        && e.getFormattedMessage().contains("userId=7")
                        && e.getFormattedMessage().contains("sessionId=s1")
                        && e.getFormattedMessage().contains("limit=2")
                        && e.getFormattedMessage().contains("type=MAX_TURNS"));
    }

    @Test
    void syncLimitRecordsAgentLimitMetric() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ReflectionTestUtils.setField(engine, "observabilityMetrics",
                new HarnessObservabilityMetrics(registry));
        properties.setMaxTurns(1);
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(toolCallWithText("partial answer", "knowledge_search"));

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isFalse();
        assertThat(registry.get("uct8086.agent.limits")
                .tag("type", "max_turns").counter().count()).isEqualTo(1.0);
    }

    @Test
    void syncMaxTurnsPreservesPartialTextAndSkipsToolsOnFinalTurn() {
        properties.setMaxTurns(1);
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(toolCallWithText("partial answer", "knowledge_search"));

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isFalse();
        assertThat(result.response()).isEqualTo("partial answer");
        assertThat(result.error()).contains("max-turns=1");
        assertThat(result.turns()).isEqualTo(1);
        assertThat(result.tokenUsage().totalTokens()).isPositive();
        verify(chatModel, times(1)).call(any(Prompt.class));
        verify(toolExecutionService, never()).execute(anyString(), anyMap(), any());
        verify(sessionManager).addMessage(7L, "s1", AgentMessage.assistant("partial answer"));
        verify(costTracker, times(1)).record(eq(7L), eq("s1"), any(TokenUsage.class));
    }

    @Test
    void syncMaxToolCallsRefusesFurtherToolsAndStopsLoop() {
        properties.setMaxToolCalls(2);
        properties.setMaxTurns(10);
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(toolCallResponse("knowledge_search", "knowledge_search"));

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isFalse();
        assertThat(result.error()).contains("max-tool-calls=2");
        assertThat(result.turns()).isEqualTo(2);
        verify(chatModel, times(2)).call(any(Prompt.class));
        verify(toolExecutionService, times(2)).execute(anyString(), anyMap(), any());
        ArgumentCaptor<Map<String, Object>> attrs = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).completeTrace(any(TraceContext.class), eq("error"), anyLong(),
                attrs.capture());
        assertThat(attrs.getValue())
                .containsEntry("limitType", "MAX_TOOL_CALLS")
                .containsEntry("limit", 2)
                .containsEntry("toolCallCount", 2);
    }

    @Test
    void syncTokenBudgetStopsAfterRoundAndPreservesGeneratedTextAndUsage() {
        properties.setRequestMaxTokens(100);
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(textResponseWithUsage("answer", 60, 50));

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isFalse();
        assertThat(result.response()).isEqualTo("answer");
        assertThat(result.error()).contains("request-max-tokens=100");
        assertThat(result.tokenUsage().inputTokens()).isEqualTo(60);
        assertThat(result.tokenUsage().outputTokens()).isEqualTo(50);
        assertThat(result.tokenUsage().totalTokens()).isEqualTo(110);
        verify(chatModel, times(1)).call(any(Prompt.class));
        verify(sessionManager).addMessage(7L, "s1", AgentMessage.assistant("answer"));
        verify(costTracker, times(1)).record(eq(7L), eq("s1"), any(TokenUsage.class));
        ArgumentCaptor<Map<String, Object>> attrs = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).completeTrace(any(TraceContext.class), eq("error"), anyLong(),
                attrs.capture());
        assertThat(attrs.getValue())
                .containsEntry("limitType", "REQUEST_TOKENS")
                .containsEntry("limit", 100L);
    }

    @Test
    void syncCostBudgetStopsWhenRequestCostExceedsLimit() {
        properties.setRequestMaxTokens(0);
        properties.setRequestMaxCost(0.0001);
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(textResponseWithUsage("costly", 5000, 5000));

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isFalse();
        assertThat(result.response()).isEqualTo("costly");
        assertThat(result.error()).contains("request-max-cost");
        assertThat(result.tokenUsage().cost()).isPositive();
        verify(chatModel, times(1)).call(any(Prompt.class));
        verify(costTracker, times(1)).record(eq(7L), eq("s1"), any(TokenUsage.class));
        ArgumentCaptor<Map<String, Object>> attrs = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).completeTrace(any(TraceContext.class), eq("error"), anyLong(),
                attrs.capture());
        assertThat(attrs.getValue()).containsEntry("limitType", "REQUEST_COST");
    }

    // -------------------------------------------------------------- streaming

    @Test
    void streamMaxTurnsStopsBeforeToolsEmitsLimitAndCompletesNormally() throws Exception {
        properties.setMaxTurns(2);
        AtomicInteger modelCalls = new AtomicInteger();
        when(chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
            modelCalls.incrementAndGet();
            return Flux.just(toolCallResponse("knowledge_search"));
        });

        RecordingSseEmitter emitter = new RecordingSseEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);

        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(emitter.normalCompletion).isTrue();
        assertThat(emitter.error).isNull();
        assertThat(modelCalls.get()).isEqualTo(2);
        verify(toolExecutionService, times(1)).execute(anyString(), anyMap(), any());
        assertThat(emitter.names()).contains("session", "limit", "done").doesNotContain("error");
        JsonNode limit = MAPPER.readTree(emitter.event("limit").data());
        assertThat(limit.get("type").asText()).isEqualTo("MAX_TURNS");
        assertThat(limit.get("limit").asInt()).isEqualTo(2);
        assertThat(limit.get("sessionId").asText()).isEqualTo("s1");
        JsonNode done = MAPPER.readTree(emitter.event("done").data());
        assertThat(done.get("limitReached").asBoolean()).isTrue();
        assertThat(done.get("limitType").asText()).isEqualTo("MAX_TURNS");
        assertThat(done.get("totalTokens").asLong()).isPositive();
        verify(costTracker, times(1)).record(eq(7L), eq("s1"), any(TokenUsage.class));
        ArgumentCaptor<Map<String, Object>> attrs = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).completeTrace(any(TraceContext.class), eq("error"), anyLong(),
                attrs.capture());
        assertThat(attrs.getValue())
                .containsEntry("limitReached", true)
                .containsEntry("limitType", "MAX_TURNS")
                .containsEntry("limit", 2)
                .containsEntry("turns", 2);
    }

    @Test
    void streamMaxTurnsPreservesPartialTextAndPersistsItOnce() throws Exception {
        properties.setMaxTurns(1);
        when(chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(
                textResponse("partial "),
                toolCallResponse("knowledge_search")));

        RecordingSseEmitter emitter = new RecordingSseEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);

        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(emitter.normalCompletion).isTrue();
        assertThat(emitter.error).isNull();
        assertThat(emitter.events("token")).anyMatch(e -> e.data().contains("partial "));
        verify(toolExecutionService, never()).execute(anyString(), anyMap(), any());
        verify(sessionManager).addMessage(7L, "s1", AgentMessage.assistant("partial "));
        verify(costTracker, times(1)).record(eq(7L), eq("s1"), any(TokenUsage.class));
        JsonNode done = MAPPER.readTree(emitter.event("done").data());
        assertThat(done.get("limitReached").asBoolean()).isTrue();
        assertThat(done.get("limitType").asText()).isEqualTo("MAX_TURNS");
    }

    @Test
    void streamMaxToolCallsRefusesFurtherToolsAndStopsLoop() throws Exception {
        properties.setMaxToolCalls(1);
        AtomicInteger modelCalls = new AtomicInteger();
        when(chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
            modelCalls.incrementAndGet();
            return Flux.just(toolCallResponse("knowledge_search", "knowledge_search"));
        });

        RecordingSseEmitter emitter = new RecordingSseEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);

        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(emitter.normalCompletion).isTrue();
        assertThat(emitter.error).isNull();
        assertThat(modelCalls.get()).isEqualTo(1);
        verify(toolExecutionService, times(1)).execute(anyString(), anyMap(), any());
        JsonNode limit = MAPPER.readTree(emitter.event("limit").data());
        assertThat(limit.get("type").asText()).isEqualTo("MAX_TOOL_CALLS");
        assertThat(limit.get("limit").asInt()).isEqualTo(1);
        JsonNode done = MAPPER.readTree(emitter.event("done").data());
        assertThat(done.get("limitType").asText()).isEqualTo("MAX_TOOL_CALLS");
        verify(costTracker, times(1)).record(eq(7L), eq("s1"), any(TokenUsage.class));
    }

    @Test
    void streamTokenBudgetStopsAndPreservesGeneratedTextWithUsage() throws Exception {
        properties.setRequestMaxTokens(100);
        when(chatModel.stream(any(Prompt.class)))
                .thenReturn(Flux.just(textResponseWithUsage("answer", 60, 50)));

        RecordingSseEmitter emitter = new RecordingSseEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);

        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(emitter.normalCompletion).isTrue();
        assertThat(emitter.error).isNull();
        assertThat(emitter.names()).contains("token", "limit", "done");
        JsonNode limit = MAPPER.readTree(emitter.event("limit").data());
        assertThat(limit.get("type").asText()).isEqualTo("REQUEST_TOKENS");
        JsonNode done = MAPPER.readTree(emitter.event("done").data());
        assertThat(done.get("limitReached").asBoolean()).isTrue();
        assertThat(done.get("inputTokens").asLong()).isEqualTo(60);
        assertThat(done.get("outputTokens").asLong()).isEqualTo(50);
        assertThat(done.get("totalTokens").asLong()).isEqualTo(110);
        verify(sessionManager).addMessage(7L, "s1", AgentMessage.assistant("answer"));
        verify(costTracker, times(1)).record(eq(7L), eq("s1"), any(TokenUsage.class));
        ArgumentCaptor<Map<String, Object>> attrs = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).completeTrace(any(TraceContext.class), eq("error"), anyLong(),
                attrs.capture());
        assertThat(attrs.getValue())
                .containsEntry("limitType", "REQUEST_TOKENS")
                .containsEntry("limit", 100L);
    }

    @Test
    void streamCostBudgetStopsWhenRequestCostExceedsLimit() throws Exception {
        properties.setRequestMaxTokens(0);
        properties.setRequestMaxCost(0.0001);
        when(chatModel.stream(any(Prompt.class)))
                .thenReturn(Flux.just(textResponseWithUsage("costly", 5000, 5000)));

        RecordingSseEmitter emitter = new RecordingSseEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);

        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(emitter.normalCompletion).isTrue();
        assertThat(emitter.error).isNull();
        JsonNode limit = MAPPER.readTree(emitter.event("limit").data());
        assertThat(limit.get("type").asText()).isEqualTo("REQUEST_COST");
        JsonNode done = MAPPER.readTree(emitter.event("done").data());
        assertThat(done.get("limitReached").asBoolean()).isTrue();
        assertThat(done.get("cost").asDouble()).isPositive();
        verify(costTracker, times(1)).record(eq(7L), eq("s1"), any(TokenUsage.class));
    }

    @Test
    void streamMultiRoundUsageAccumulatesAndIsBilledExactlyOnce() throws Exception {
        AtomicInteger modelCalls = new AtomicInteger();
        when(chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
            if (modelCalls.incrementAndGet() == 1) {
                return Flux.just(toolCallResponseWithUsage(100, 20, "knowledge_search"));
            }
            return Flux.just(textResponseWithUsage("final answer", 200, 30));
        });

        RecordingSseEmitter emitter = new RecordingSseEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);

        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(emitter.normalCompletion).isTrue();
        assertThat(emitter.error).isNull();
        assertThat(emitter.names()).contains("token", "done").doesNotContain("limit");
        verify(chatModel, times(2)).stream(any(Prompt.class));
        ArgumentCaptor<TokenUsage> usageCaptor = ArgumentCaptor.forClass(TokenUsage.class);
        verify(costTracker, times(1)).record(eq(7L), eq("s1"), usageCaptor.capture());
        assertThat(usageCaptor.getValue().inputTokens()).isEqualTo(300);
        assertThat(usageCaptor.getValue().outputTokens()).isEqualTo(50);
        assertThat(usageCaptor.getValue().totalTokens()).isEqualTo(350);
        JsonNode done = MAPPER.readTree(emitter.event("done").data());
        assertThat(done.get("inputTokens").asLong()).isEqualTo(300);
        assertThat(done.get("outputTokens").asLong()).isEqualTo(50);
        ArgumentCaptor<Map<String, Object>> attrs = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).completeTrace(any(TraceContext.class), eq("ok"), anyLong(),
                attrs.capture());
        assertThat(attrs.getValue())
                .containsEntry("inputTokens", 300L)
                .containsEntry("outputTokens", 50L)
                .containsEntry("turns", 2)
                .containsEntry("toolCallCount", 1);
    }

    // ------------------------------------------------------- MCP tool gate

    @Test
    void mcpCallbacksShareTheSameMaxToolCallsGate() {
        when(toolRegistry.getAll()).thenReturn(List.of());
        ToolCallback mcp = mock(ToolCallback.class);
        when(mcp.getToolDefinition()).thenReturn(ToolDefinition.builder()
                .name("mcp_demo").description("demo").inputSchema("{}").build());
        when(mcp.call(anyString())).thenReturn("mcp-result");
        when(mcpConnectionManager.getToolCallbacks(7L)).thenReturn(List.of(mcp));

        AgentLoopStats stats = new AgentLoopStats();
        AgentLoopGuard guard = new AgentLoopGuard(10, 1, 0L, 0.0,
                0.435, 0.28, stats, () -> false, 10L);
        ToolCallback[] callbacks = ReflectionTestUtils.invokeMethod(engine, "buildToolCallbacks",
                7L, new ToolExecutionContext("s1", null, PermissionMode.AUTO),
                Set.of(), stats, guard);
        assertThat(callbacks).isNotNull().hasSize(1);

        assertThat(callbacks[0].call("{\"x\":1}")).isEqualTo("mcp-result");
        String second = callbacks[0].call("{\"x\":2}");

        assertThat(second).contains("Error:").contains("max-tool-calls=1");
        verify(mcp, times(1)).call(anyString());
        assertThat(stats.toolCalls()).isEqualTo(1);
        assertThat(guard.limit()).isEqualTo(AgentLoopGuard.Limit.MAX_TOOL_CALLS);
    }
}
