package uct8086.ai.core.engine;

import org.junit.jupiter.api.AfterEach;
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
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.context.ContextCompressionService;
import uct8086.ai.core.context.ContextSummaryRenderer;
import uct8086.ai.core.context.SessionSummary;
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

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies AgentEngine integration with context compression: summary injection into the
 * system prompt, summary-path history assembly, legacy fallback when disabled/no summary
 * or on failure, and summaryVersion/usedSummary trace attributes on sync and stream.
 */
class AgentEngineContextCompressionTest {

    private static final String SUMMARY_JSON = """
            {"goal":"确认年假规则","confirmedFacts":["年假12.5天"],
             "constraints":["2027年1月18号前有效"],
             "permissions":["审批权限仅限部门经理"],
             "entities":["星巴克"],"decisions":["按制度执行"],
             "toolResults":[{"tool":"knowledge_search","summary":"命中制度","reference":"artifact:doc#1"}],
             "openQuestions":["积分假怎么申请"],"pinnedFacts":["12.5天","部门经理"]}
            """;

    private HarnessProperties properties;
    private ChatModel chatModel;
    private SessionManager sessionManager;
    private QueryRewriteService queryRewriteService;
    private TraceRecorder traceRecorder;
    private ContextCompressionService compressionService;
    private AgentEngine engine;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        properties.getSkills().setEnabled(false);
        properties.setSystemPrompt(null);
        chatModel = mock(ChatModel.class);
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        sessionManager = mock(SessionManager.class);
        queryRewriteService = mock(QueryRewriteService.class);
        traceRecorder = mock(TraceRecorder.class);
        compressionService = mock(ContextCompressionService.class);

        engine = new AgentEngine(
                chatModel,
                toolRegistry,
                mock(ToolExecutionService.class),
                new PromptAssembler(toolRegistry),
                sessionManager,
                mock(CostTracker.class),
                mock(PermissionChecker.class),
                properties,
                mock(ApplicationContext.class),
                mock(McpConnectionManager.class),
                mock(ChatMetrics.class),
                mock(SkillRegistry.class),
                mock(MemoryVectorService.class),
                queryRewriteService);
        ReflectionTestUtils.setField(engine, "traceRecorder", traceRecorder);
        ReflectionTestUtils.setField(engine, "environment",
                new MockEnvironment().withProperty("spring.ai.openai.chat.options.model", "deepseek-v4-pro"));
        ReflectionTestUtils.setField(engine, "contextCompressionService", compressionService);

        when(sessionManager.getSession(7L, "s1")).thenReturn(Optional.of(
                new SessionManager.ConversationSession("s1", "session",
                        Instant.parse("2026-01-02T03:04:05Z"),
                        Instant.parse("2026-01-02T03:04:05Z"), 0)));
        when(sessionManager.getMessages(7L, "s1")).thenReturn(List.of());
        when(queryRewriteService.rewriteAndPersist(7L, "s1", "raw question"))
                .thenReturn(new QueryRewriteResult("raw question", null, false));
        when(chatModel.getOptions()).thenReturn(OpenAiChatOptions.builder().build());
    }

    @AfterEach
    void tearDown() {
        // no persistent resources in AgentEngine mocked tests
    }

    private static SessionSummary summary() {
        String text = ContextSummaryRenderer.renderFromStorage(SUMMARY_JSON, null, 3000);
        return new SessionSummary(1L, 7L, "s1", 2, 10L, text, SUMMARY_JSON,
                "[\"12.5天\",\"部门经理\"]", 80, 6, "deepseek-flash", "v1",
                18L, LocalDateTime.now());
    }

    private static ContextCompressionService.PreparedContext preparedWithSummary() {
        return new ContextCompressionService.PreparedContext(
                List.of(AgentMessage.user("最近原始消息A"), AgentMessage.assistant("最近原始消息B")),
                summary(), "compressed");
    }

    private static List<AgentMessage> legacyHistory(int count) {
        List<AgentMessage> out = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            out.add(i % 2 == 1 ? AgentMessage.user("legacy-" + i) : AgentMessage.assistant("legacy-" + i));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> captureRequestCompleteAttrs() {
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).completeTrace(any(TraceContext.class), anyString(), anyLong(), captor.capture());
        return captor.getValue();
    }

    private static List<String> promptTexts(Prompt prompt) {
        return prompt.getInstructions().stream().map(m -> m.getText() == null ? "" : m.getText()).toList();
    }

    @Test
    void syncInjectsSummaryBlockAndUsesSummaryHistoryAndTracesVersion() {
        when(compressionService.prepareContext(eq(7L), eq("s1"), eq("raw question"), anyString()))
                .thenReturn(preparedWithSummary());
        when(chatModel.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage("answer")))));

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isTrue();
        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        Prompt prompt = promptCaptor.getValue();
        String system = prompt.getSystemMessage().getText();
        assertThat(system)
                .contains("You are an AI agent powered by the UCT8086")
                .contains("Safety Guidelines")
                .contains("Conversation Summary")
                .contains("covers up to message #10")
                .contains("version v2")
                .contains("Goal: 确认年假规则")
                .contains("Pinned critical facts")
                .contains("12.5天")
                .contains("部门经理")
                .contains("artifact:doc#1")
                .contains("不要编造摘要中未出现的事实");
        List<String> instructions = promptTexts(prompt);
        assertThat(instructions)
                .contains("最近原始消息A", "最近原始消息B", "raw question")
                .doesNotContain("legacy-1");
        verify(sessionManager).addMessage(7L, "s1", AgentMessage.user("raw question"));

        Map<String, Object> attrs = captureRequestCompleteAttrs();
        assertThat(attrs.get("usedSummary")).isEqualTo(true);
        assertThat(attrs.get("summaryVersion")).isEqualTo(2L);
        assertThat(attrs.get("contextCompressionOutcome")).isEqualTo("compressed");
    }

    @Test
    void streamInjectsSummaryBlockAndTracesSummaryVersion() throws Exception {
        when(compressionService.prepareContext(eq(7L), eq("s1"), eq("raw question"), anyString()))
                .thenReturn(preparedWithSummary());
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

        engine.executeStream(7L, "raw question", "s1", emitter);

        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).stream(promptCaptor.capture());
        String system = promptCaptor.getValue().getSystemMessage().getText();
        assertThat(system)
                .contains("Conversation Summary")
                .contains("covers up to message #10")
                .contains("version v2")
                .contains("12.5天")
                .contains("部门经理");
        assertThat(promptTexts(promptCaptor.getValue()))
                .contains("最近原始消息A", "最近原始消息B", "raw question");
        Map<String, Object> attrs = captureRequestCompleteAttrs();
        assertThat(attrs.get("usedSummary")).isEqualTo(true);
        assertThat(attrs.get("summaryVersion")).isEqualTo(2L);
        assertThat(attrs.get("contextCompressionOutcome")).isEqualTo("compressed");
    }

    @Test
    void noSummaryFallsBackToLegacyMaxHistoryMessagesWindow() {
        when(sessionManager.getMessages(7L, "s1")).thenReturn(legacyHistory(12));
        when(compressionService.prepareContext(eq(7L), eq("s1"), eq("raw question"), anyString()))
                .thenReturn(new ContextCompressionService.PreparedContext(null, null, "skipped"));
        when(chatModel.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage("answer")))));

        engine.execute(7L, "raw question", "s1");

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        Prompt prompt = promptCaptor.getValue();
        assertThat(prompt.getSystemMessage().getText()).doesNotContain("Conversation Summary");
        List<String> instructions = promptTexts(prompt);
        assertThat(instructions)
                .contains("legacy-3", "legacy-12", "raw question")
                .doesNotContain("legacy-1", "legacy-2");
        Map<String, Object> attrs = captureRequestCompleteAttrs();
        assertThat(attrs.get("usedSummary")).isEqualTo(false);
        assertThat(attrs).doesNotContainKey("summaryVersion");
        assertThat(attrs.get("contextCompressionOutcome")).isEqualTo("skipped");
    }

    @Test
    void disabledCompressionSkipsServiceAndKeepsLegacyHistory() {
        properties.getContextCompression().setEnabled(false);
        when(sessionManager.getMessages(7L, "s1")).thenReturn(legacyHistory(4));
        when(chatModel.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage("answer")))));

        engine.execute(7L, "raw question", "s1");

        verify(compressionService, never()).prepareContext(any(), any(), any(), any());
        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        assertThat(promptCaptor.getValue().getSystemMessage().getText())
                .doesNotContain("Conversation Summary");
        assertThat(promptTexts(promptCaptor.getValue()))
                .contains("legacy-1", "legacy-4", "raw question");
        Map<String, Object> attrs = captureRequestCompleteAttrs();
        assertThat(attrs.get("usedSummary")).isEqualTo(false);
        assertThat(attrs.get("contextCompressionOutcome")).isEqualTo("disabled");
    }

    @Test
    void compressionServiceExceptionFallsBackToLegacyHistoryWithoutBlockingChat() {
        when(compressionService.prepareContext(eq(7L), eq("s1"), eq("raw question"), anyString()))
                .thenThrow(new RuntimeException("boom"));
        when(sessionManager.getMessages(7L, "s1")).thenReturn(legacyHistory(3));
        when(chatModel.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage("answer")))));

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isTrue();
        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        assertThat(promptCaptor.getValue().getSystemMessage().getText())
                .doesNotContain("Conversation Summary");
        assertThat(promptTexts(promptCaptor.getValue()))
                .contains("legacy-1", "legacy-3", "raw question");
        Map<String, Object> attrs = captureRequestCompleteAttrs();
        assertThat(attrs.get("usedSummary")).isEqualTo(false);
        assertThat(attrs.get("contextCompressionOutcome")).isEqualTo("failed");
    }

    @Test
    void summaryBlockIsBoundedBySummaryMaxChars() {
        properties.getContextCompression().setSummaryMaxChars(600);
        when(compressionService.prepareContext(eq(7L), eq("s1"), eq("raw question"), anyString()))
                .thenReturn(preparedWithSummary());
        when(chatModel.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage("answer")))));

        engine.execute(7L, "raw question", "s1");

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        String system = promptCaptor.getValue().getSystemMessage().getText();
        int start = system.indexOf("--- Conversation Summary");
        assertThat(start).isGreaterThanOrEqualTo(0);
        // summary block obeys summary-max-chars cap (footer may be truncated at the cap)
        assertThat(system.substring(start).length()).isLessThanOrEqualTo(600);
    }

    @Test
    void preprocessedHistoryWithoutSummaryIsUsedAndKeepsSystemPromptSafetyAndCurrentQuery() {
        String placeholder = "[tool result cleared | tool=knowledge_search | tool_call_id=call_1 "
                + "| msg #3 | pointer=harness_message #3]\n"
                + "key_facts: 12.5天; 审批权限仅限部门经理";
        when(compressionService.prepareContext(eq(7L), eq("s1"), eq("raw question"), anyString()))
                .thenReturn(new ContextCompressionService.PreparedContext(
                        List.of(AgentMessage.user(placeholder), AgentMessage.assistant("最近原始消息")),
                        null, "skipped"));
        when(chatModel.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage("answer")))));

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isTrue();
        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        Prompt prompt = promptCaptor.getValue();
        String system = prompt.getSystemMessage().getText();
        assertThat(system)
                .contains("You are an AI agent powered by the UCT8086")
                .contains("Safety Guidelines")
                .doesNotContain("Conversation Summary");
        List<String> instructions = promptTexts(prompt);
        assertThat(instructions)
                .contains(placeholder, "最近原始消息", "raw question")
                .doesNotContain("legacy-1");
        Map<String, Object> attrs = captureRequestCompleteAttrs();
        assertThat(attrs.get("usedSummary")).isEqualTo(false);
        assertThat(attrs).doesNotContainKey("summaryVersion");
        assertThat(attrs.get("contextCompressionOutcome")).isEqualTo("skipped");
    }
}
