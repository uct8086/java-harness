package uct8086.ai.core.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.env.MockEnvironment;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.common.model.ConversationState.SlotValue;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.core.lock.RedisLockService;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.metrics.HarnessObservabilityMetrics;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.persistence.MessageEntity;
import uct8086.ai.persistence.MessageMapper;
import uct8086.ai.persistence.SessionSummaryEntity;
import uct8086.ai.persistence.SessionSummaryMapper;

/**
 * Service-level tests for the deterministic tool-result pre-layer: threshold gating
 * (no rewrite below threshold), batch clear/fold above threshold, recent-K and
 * non-tool/system/state protection, pointer back-lookup, fail-open, isolation and
 * compatibility with the existing rolling-summary chain.
 */
class ContextCompressionPreLayerTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();

    private ChatModel chatModel;
    private HarnessProperties properties;
    private MessageMapper messageMapper;
    private SessionSummaryMapper summaryMapper;
    private SessionManager sessionManager;
    private CostTracker costTracker;
    private TraceRecorder traceRecorder;
    private SimpleMeterRegistry meterRegistry;
    private RedisLockService lockService;
    private MockEnvironment environment;
    private ContextCompressionService service;

    private final Map<String, SessionSummaryEntity> store = new HashMap<>();
    private final List<SessionSummaryEntity> inserted = new ArrayList<>();

    @BeforeEach
    void setUp() {
        chatModel = mock(ChatModel.class);
        properties = new HarnessProperties();
        HarnessProperties.ContextCompression cfg = properties.getContextCompression();
        cfg.setContextWindowTokens(3000L);
        cfg.setReserveOutputTokens(10L);
        cfg.setTriggerRatio(0.5);
        cfg.setKeepRecentMessages(2);
        cfg.setMinArchiveMessages(2);
        cfg.setMaxCompressRounds(1);
        cfg.setMaxInputChars(12000);
        cfg.setSummaryMaxChars(1000);
        cfg.setTimeoutMs(1000);
        cfg.setModel("deepseek-flash");
        cfg.setRedactEnabled(true);
        cfg.setPreLayerEnabled(true);
        cfg.setPreLayerTriggerRatio(0.1);
        cfg.setPreLayerMinToolChars(100);
        cfg.setPreLayerFoldMaxChars(300);
        cfg.setPreLayerClearWindowMessages(2);
        cfg.setPreLayerMaxPreservedFacts(5);
        cfg.setPreLayerPlaceholderMaxChars(400);

        messageMapper = mock(MessageMapper.class);
        summaryMapper = mock(SessionSummaryMapper.class);
        sessionManager = mock(SessionManager.class);
        costTracker = mock(CostTracker.class);
        traceRecorder = mock(TraceRecorder.class);
        meterRegistry = new SimpleMeterRegistry();
        lockService = new RedisLockService((StringRedisTemplate) null);
        environment = new MockEnvironment()
                .withProperty("spring.ai.openai.chat.options.model", "deepseek-v4-pro");

        when(summaryMapper.findLatest(anyLong(), anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0) + ":" + inv.getArgument(1);
            return store.get(key);
        });
        when(summaryMapper.insert(any(SessionSummaryEntity.class))).thenAnswer(inv -> {
            SessionSummaryEntity e = inv.getArgument(0);
            String key = e.getUserId() + ":" + e.getSessionId();
            SessionSummaryEntity cur = store.get(key);
            if (cur != null && e.getVersion() <= cur.getVersion()) {
                throw new org.springframework.dao.DuplicateKeyException("Duplicate entry");
            }
            e.setId(100L + inserted.size());
            inserted.add(e);
            store.put(key, e);
            return 1;
        });
        when(messageMapper.findRecentByUserIdAndSessionId(anyLong(), anyString(), anyInt()))
                .thenReturn(List.of());
        when(sessionManager.getState(anyLong(), anyString())).thenReturn(Optional.empty());

        service = new ContextCompressionService(chatModel, properties, MAPPER, messageMapper,
                new SessionSummaryService(summaryMapper), sessionManager, costTracker,
                lockService, environment, traceRecorder,
                new HarnessObservabilityMetrics(meterRegistry));
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    // ========== Helpers ==========

    private static MessageEntity msg(long id, String role, String content) {
        MessageEntity e = new MessageEntity();
        e.setId(id);
        e.setUserId(7L);
        e.setSessionId("s1");
        e.setRole(role);
        e.setContent(content);
        e.setCreatedAt(LocalDateTime.now());
        return e;
    }

    private static MessageEntity tool(long id, String content, String toolCallId) {
        MessageEntity e = msg(id, "TOOL", content);
        e.setToolCallId(toolCallId);
        return e;
    }

    private static MessageEntity call(long id, String callId, String toolName) {
        MessageEntity e = msg(id, "ASSISTANT", "calling " + toolName);
        e.setToolCallsJson("[{\"id\":\"" + callId + "\",\"name\":\"" + toolName
                + "\",\"arguments\":\"{}\"}]");
        return e;
    }

    private void stubHistory(List<MessageEntity> history) {
        when(messageMapper.findRecentByUserIdAndSessionId(anyLong(), anyString(), anyInt()))
                .thenReturn(history);
    }

    private static ChatResponse response(String text) {
        return new ChatResponse(
                List.of(new Generation(new AssistantMessage(text))),
                ChatResponseMetadata.builder().usage(new DefaultUsage(80, 40)).build());
    }

    private void stubLlm(String json) {
        when(chatModel.call(any(Prompt.class))).thenReturn(response(json));
    }

    private void seedOldSummary(long upTo, String text, String json, String pinned) {
        SessionSummaryEntity e = new SessionSummaryEntity();
        e.setId(1L);
        e.setUserId(7L);
        e.setSessionId("s1");
        e.setVersion(1);
        e.setUpToMessageId(upTo);
        e.setSummaryText(text);
        e.setSummaryJson(json);
        e.setPinnedFactsJson(pinned);
        e.setTokenCount(TokenEstimator.estimate(text));
        e.setSourceMessageCount(1);
        e.setModel("deepseek-flash");
        e.setPromptVersion("v1");
        e.setDurationMs(5L);
        e.setCreatedAt(LocalDateTime.now());
        store.put("7:s1", e);
    }

    private static List<MessageEntity> toolHeavyHistory() {
        return new ArrayList<>(List.of(
                msg(1, "USER", "问题"),
                call(2, "call_1", "knowledge_search"),
                tool(3, "年假12.5天。审批权限仅限部门经理。2027年1月18号前有效。" + "旧".repeat(400),
                        "call_1"),
                msg(4, "USER", "中间"),
                call(5, "call_2", "read_file"),
                tool(6, "报销规则：差旅餐补每天80元，2026年12月31日前执行；"
                        + "财务审批权限仅限财务经理。" + "新".repeat(400), "call_2"),
                msg(7, "USER", "最近1"),
                tool(8, "受保护".repeat(300), "call_2"),
                msg(9, "ASSISTANT", "最近2")));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> summaryAttrs() {
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder, atLeastOnce()).record(eq("context_compress"),
                eq("session.summary"), anyString(), anyLong(), captor.capture());
        return captor.getAllValues();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> preprocessAttrs() {
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder, atLeastOnce()).record(eq("context_compress"), eq("session.preprocess"),
                anyString(), anyLong(), captor.capture());
        List<Map<String, Object>> all = captor.getAllValues();
        return all.get(all.size() - 1);
    }

    private double preprocessCounter(String outcome) {
        return meterRegistry.get("uct8086.context.preprocess")
                .tag("outcome", outcome).counter().count();
    }

    private double preprocessAction(String action) {
        return meterRegistry.get("uct8086.context.preprocess.messages")
                .tag("action", action).counter().count();
    }

    // ========== Tests ==========

    @Test
    void belowPreLayerThresholdDoesNotRewriteHistoryAndIsStable() {
        properties.getContextCompression().setContextWindowTokens(64000L);
        seedOldSummary(1, "Goal: 旧摘要", "{\"goal\":\"旧摘要\",\"pinnedFacts\":[]}", "[]");
        String rawTool = "原始工具结果12.5天。" + "原".repeat(500);
        MessageEntity tool = tool(3, rawTool, "call_1");
        List<MessageEntity> history = new ArrayList<>(List.of(
                msg(1, "USER", "旧问题"),
                call(2, "call_1", "knowledge_search"),
                tool,
                msg(4, "USER", "最近1"),
                msg(5, "ASSISTANT", "最近2")));
        stubHistory(history);

        ContextCompressionService.PreparedContext first =
                service.prepareContext(7L, "s1", "当前问题", "BASE");
        ContextCompressionService.PreparedContext second =
                service.prepareContext(7L, "s1", "当前问题", "BASE");

        assertThat(first.outcome()).isEqualTo("skipped");
        assertThat(first.history()).isNotNull();
        assertThat(first.history()).extracting(m -> m.content())
                .contains(rawTool)
                .noneMatch(c -> c.contains("[tool result"));
        assertThat(second.history()).extracting(m -> m.content())
                .containsExactlyElementsOf(first.history().stream().map(m -> m.content()).toList());
        assertThat(tool.getContent()).isEqualTo(rawTool);
        verify(chatModel, never()).call(any(Prompt.class));
        assertThat(summaryAttrs().get(0))
                .containsEntry("preLayerTriggered", false)
                .containsEntry("preLayerOutcome", "skipped");
        assertThat(preprocessCounter("skipped")).isEqualTo(2.0);
        verify(traceRecorder, never()).record(eq("context_compress"), eq("session.preprocess"),
                anyString(), anyLong(), any());
    }

    @Test
    void overThresholdBatchClearsOldFoldsRecentSkipsSummaryWhenSavingsEnough() {
        List<MessageEntity> history = toolHeavyHistory();
        stubHistory(history);
        MessageEntity originalOldTool = history.get(2);
        String oldRaw = originalOldTool.getContent();

        ContextCompressionService.PreparedContext result =
                service.prepareContext(7L, "s1", "当前问题", "BASE");

        // Pre-layer savings bring the context below the summary trigger => no LLM call.
        assertThat(result.outcome()).isEqualTo("skipped");
        assertThat(result.summary()).isNull();
        assertThat(result.history()).isNotNull();
        verify(chatModel, never()).call(any(Prompt.class));
        assertThat(inserted).isEmpty();

        List<String> contents = result.history().stream().map(m -> m.content()).toList();
        assertThat(contents.get(2))
                .contains("[tool result cleared")
                .contains("tool=knowledge_search")
                .contains("tool_call_id=call_1")
                .contains("msg #3")
                .contains("pointer=harness_message #3")
                .contains("12.5天")
                .contains("审批权限仅限部门经理")
                .contains("2027年1月18号");
        assertThat(contents.get(5))
                .contains("[tool result folded")
                .contains("tool=read_file")
                .contains("msg #6")
                .contains("head:")
                .contains("tail:")
                .contains("80元")
                .contains("财务经理");
        // Protected recent K (#8 tool + #9 assistant) and non-tool rows unchanged.
        assertThat(contents.get(7)).isEqualTo("受保护".repeat(300));
        assertThat(contents.get(0)).isEqualTo("问题");
        assertThat(contents.get(3)).isEqualTo("中间");
        assertThat(contents.get(8)).isEqualTo("最近2");
        // Raw harness_message entity is never modified; pointer allows re-read.
        assertThat(originalOldTool.getContent()).isEqualTo(oldRaw);

        Map<String, Object> preAttrs = preprocessAttrs();
        assertThat(preAttrs)
                .containsEntry("outcome", "preprocessed")
                .containsEntry("clearedCount", 1)
                .containsEntry("foldedCount", 1);
        assertThat(((Number) preAttrs.get("savedTokens")).longValue()).isGreaterThan(0L);
        assertThat(preAttrs.toString()).doesNotContain("12.5天").doesNotContain("旧");
        Map<String, Object> summary = summaryAttrs().get(0);
        assertThat(summary)
                .containsEntry("outcome", "skipped")
                .containsEntry("reason", "below_threshold")
                .containsEntry("preLayerTriggered", true)
                .containsEntry("preLayerOutcome", "preprocessed")
                .containsEntry("preLayerCleared", 1)
                .containsEntry("preLayerFolded", 1);
        assertThat(preprocessCounter("preprocessed")).isEqualTo(1.0);
        assertThat(preprocessAction("cleared")).isEqualTo(1.0);
        assertThat(preprocessAction("folded")).isEqualTo(1.0);
        assertThat(meterRegistry.get("uct8086.context.preprocess.saved_tokens")
                .tag("outcome", "preprocessed").counter().count()).isGreaterThan(0.0);

        // Same input yields the same assembled history (deterministic / cache friendly).
        ContextCompressionService.PreparedContext again =
                service.prepareContext(7L, "s1", "当前问题", "BASE");
        assertThat(again.history()).extracting(m -> m.content())
                .containsExactlyElementsOf(contents);
    }

    @Test
    void preprocessedToolResultsFlowIntoSummaryPromptAndKeepStateSlotsAndFacts() {
        HarnessProperties.ContextCompression cfg = properties.getContextCompression();
        cfg.setContextWindowTokens(120L);
        cfg.setReserveOutputTokens(10L);
        cfg.setTriggerRatio(0.2); // trigger = 22
        cfg.setPreLayerTriggerRatio(0.1); // pre-layer triggered well before summary
        cfg.setPreLayerClearWindowMessages(1);
        ConversationState state = new ConversationState(
                ConversationState.CURRENT_SCHEMA_VERSION, "leave", "query_days",
                Map.of("subject", new SlotValue("星巴克", "user")),
                List.of(), null, Instant.now());
        when(sessionManager.getState(7L, "s1")).thenReturn(Optional.of(state));
        String toolRaw = "年假12.5天。审批权限仅限部门经理。2027年1月18号前有效。" + "旧".repeat(400);
        List<MessageEntity> history = new ArrayList<>(List.of(
                msg(1, "USER", "年假12.5天。审批权限仅限部门经理。2027年1月18号前有效。"),
                call(2, "call_1", "knowledge_search"),
                tool(3, toolRaw, "call_1"),
                msg(4, "USER", "继续"),
                msg(5, "ASSISTANT", "好的"),
                msg(6, "USER", "最近1"),
                msg(7, "ASSISTANT", "最近2")));
        stubHistory(history);
        stubLlm("""
                {"goal":"年假与差旅","confirmedFacts":["年假12.5天","2027年1月18号前有效",
                 "差旅餐补每天80元"],"permissions":["审批权限仅限部门经理"],
                 "entities":["星巴克"],"pinnedFacts":["12.5天","2027年1月18号","部门经理","星巴克"]}
                """);

        ContextCompressionService.PreparedContext result =
                service.prepareContext(7L, "s1", "当前问题", "BASE");

        assertThat(result.outcome()).isEqualTo("compressed");
        assertThat(result.summary()).isNotNull();
        assertThat(result.summary().version()).isEqualTo(1);
        assertThat(inserted).hasSize(1);
        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        String promptText = promptCaptor.getValue().getUserMessage().getText();
        assertThat(promptText)
                .contains("[msg #3 TOOL]")
                .contains("[tool result cleared")
                .contains("msg #3")
                .contains("harness_message #3")
                .contains("tool=knowledge_search")
                .contains("12.5天")
                .contains("审批权限仅限部门经理")
                .contains("2027年1月18号")
                .contains("[SLOT] 星巴克")
                .contains("\"subject\":\"星巴克\"");
        assertThat(promptCaptor.getValue().getSystemMessage().getText())
                .contains("Context Compressor");
        assertThat(toolRaw).contains("旧");
        assertThat(history.get(2).getContent()).isEqualTo(toolRaw);
        assertThat(state.slots().get("subject").value()).isEqualTo("星巴克");
        Map<String, Object> compressedAttrs = summaryAttrs().get(0);
        assertThat(compressedAttrs)
                .containsEntry("outcome", "compressed")
                .containsEntry("preLayerOutcome", "preprocessed")
                .containsEntry("preLayerCleared", 1);
    }

    @Test
    void preprocessorExceptionFailsOpenToExistingCompressionBehavior() {
        HarnessProperties.ContextCompression cfg = properties.getContextCompression();
        cfg.setContextWindowTokens(120L);
        cfg.setReserveOutputTokens(10L);
        cfg.setTriggerRatio(0.2);
        cfg.setPreLayerTriggerRatio(0.1);
        cfg.setPreLayerClearWindowMessages(1);
        MessageEntity failingTool = new MessageEntity() {
            private int contentCalls;

            @Override
            public String getContent() {
                if (contentCalls++ == 0) {
                    throw new IllegalStateException("boom");
                }
                return super.getContent();
            }
        };
        failingTool.setId(3L);
        failingTool.setUserId(7L);
        failingTool.setSessionId("s1");
        failingTool.setRole("TOOL");
        failingTool.setToolCallId("call_1");
        failingTool.setContent("普通工具输出".repeat(50));
        failingTool.setCreatedAt(LocalDateTime.now());
        List<MessageEntity> history = new ArrayList<>(List.of(
                msg(1, "USER", "问题"),
                call(2, "call_1", "knowledge_search"),
                failingTool,
                msg(4, "USER", "继续"),
                msg(5, "ASSISTANT", "好的"),
                msg(6, "USER", "最近1"),
                msg(7, "ASSISTANT", "最近2")));
        stubHistory(history);
        stubLlm("""
                {"goal":"普通对话","confirmedFacts":["普通工具输出"],
                 "pinnedFacts":["普通工具输出"]}
                """);

        ContextCompressionService.PreparedContext result =
                service.prepareContext(7L, "s1", "当前问题", "BASE");

        // Pre-layer failed, but existing summary chain still completed.
        assertThat(result.outcome()).isEqualTo("compressed");
        assertThat(result.summary()).isNotNull();
        assertThat(inserted).hasSize(1);
        assertThat(failingTool.getContent()).isEqualTo("普通工具输出".repeat(50));
        assertThat(summaryAttrs().get(0))
                .containsEntry("outcome", "compressed")
                .containsEntry("preLayerOutcome", "failed")
                .containsEntry("preLayerReason", "estimate_error");
        assertThat(preprocessAttrs())
                .containsEntry("outcome", "failed")
                .containsEntry("reason", "estimate_error");
        assertThat(preprocessCounter("failed")).isEqualTo(1.0);
    }

    @Test
    void usersAndSessionsAreIsolatedForPreLayerPlaceholders() {
        List<MessageEntity> user7 = toolHeavyHistory();
        List<MessageEntity> user8 = new ArrayList<>(List.of(
                msg(21, "USER", "订单问题"),
                call(22, "call_a", "query_order"),
                tool(23, "订单号 ORD-9999-001，金额300元。" + "八".repeat(400), "call_a"),
                msg(24, "USER", "中间"),
                msg(25, "ASSISTANT", "好"),
                msg(26, "USER", "继续"),
                msg(27, "ASSISTANT", "嗯"),
                msg(28, "USER", "最近1"),
                msg(29, "ASSISTANT", "最近2")));
        user8.forEach(m -> {
            m.setUserId(8L);
            m.setSessionId("s2");
        });
        when(messageMapper.findRecentByUserIdAndSessionId(anyLong(), anyString(), anyInt()))
                .thenAnswer(inv -> {
                    long uid = inv.getArgument(0);
                    String sid = inv.getArgument(1);
                    return uid == 7L && "s1".equals(sid) ? user7 : user8;
                });

        ContextCompressionService.PreparedContext first =
                service.prepareContext(7L, "s1", "问题一", "BASE");
        ContextCompressionService.PreparedContext second =
                service.prepareContext(8L, "s2", "问题二", "BASE");

        assertThat(first.history()).extracting(m -> m.content())
                .anyMatch(c -> c.contains("msg #3") && c.contains("knowledge_search"))
                .noneMatch(c -> c.contains("ORD-9999-001"));
        assertThat(second.history()).extracting(m -> m.content())
                .anyMatch(c -> c.contains("msg #23") && c.contains("query_order")
                        && c.contains("ORD-9999-001"))
                .noneMatch(c -> c.contains("msg #3 ") || c.contains("tool=knowledge_search"));
        assertThat(user7.get(2).getContent()).contains("年假12.5天");
        assertThat(user8.get(2).getContent()).contains("ORD-9999-001");
        assertThat(preprocessCounter("preprocessed")).isEqualTo(2.0);
    }

    @Test
    void disabledPreLayerKeepsLegacyFallbackAndDoesNotRewriteHistory() {
        properties.getContextCompression().setPreLayerEnabled(false);
        List<MessageEntity> history = toolHeavyHistory();
        stubHistory(history);

        ContextCompressionService.PreparedContext result =
                service.prepareContext(7L, "s1", "当前问题", "BASE");

        // Raw history is ~1.2k tokens: over the old 1495? no => skipped below summary
        // threshold; legacy window fallback stays unchanged (history=null marker).
        assertThat(result.outcome()).isEqualTo("skipped");
        assertThat(result.history()).isNull();
        assertThat(history.get(2).getContent()).contains("年假12.5天");
        assertThat(history.get(2).getContent()).doesNotContain("[tool result");
        assertThat(summaryAttrs().get(0)).doesNotContainKey("preLayerOutcome");
        verify(traceRecorder, never()).record(eq("context_compress"), eq("session.preprocess"),
                anyString(), anyLong(), any());
        assertThat(meterRegistry.find("uct8086.context.preprocess").counter()).isNull();
    }
}
