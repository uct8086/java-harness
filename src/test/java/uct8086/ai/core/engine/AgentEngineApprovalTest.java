package uct8086.ai.core.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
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
import reactor.core.publisher.Flux;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.approval.ToolApprovalService;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.conversation.QueryRewriteResult;
import uct8086.ai.core.conversation.QueryRewriteService;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.core.hook.HookManager;
import uct8086.ai.core.permission.DefaultPermissionChecker;
import uct8086.ai.core.permission.PermissionChecker;
import uct8086.ai.core.prompt.PromptAssembler;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.core.tool.AbstractTool;
import uct8086.ai.core.tool.DefaultToolExecutionService;
import uct8086.ai.core.tool.ToolExecutionService;
import uct8086.ai.core.tool.ToolRegistry;
import uct8086.ai.mcp.service.McpConnectionManager;
import uct8086.ai.memory.service.MemoryVectorService;
import uct8086.ai.metrics.ChatMetrics;
import uct8086.ai.observability.TraceContext;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.skills.service.SkillRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * End-to-end approval flow through the real permission checker + tool execution
 * service: streaming runs emit {@code approval_required} and block until approved /
 * denied / timed out / cancelled; synchronous runs deny by default (opt-in auto
 * approve); approval waits never bypass the P0-1 tool-call budget; trace records the
 * approval decision without leaking sanitized-away arguments.
 */
class AgentEngineApprovalTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();

    private ChatModel chatModel;
    private ToolRegistry toolRegistry;
    private ToolExecutionService toolExecutionService;
    private SessionManager sessionManager;
    private CostTracker costTracker;
    private PermissionChecker permissionChecker;
    private HarnessProperties properties;
    private McpConnectionManager mcpConnectionManager;
    private QueryRewriteService queryRewriteService;
    private TraceRecorder traceRecorder;
    private ToolApprovalService approvalService;
    private AtomicInteger probeExecutions;
    private AgentEngine engine;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        properties.getSkills().setEnabled(false);
        properties.setSystemPrompt("BASE PROMPT");
        properties.setRetryEnabled(false);
        chatModel = mock(ChatModel.class);
        toolRegistry = new ToolRegistry();
        probeExecutions = new AtomicInteger();
        toolRegistry.register(new ProbeWriteTool(probeExecutions));
        sessionManager = mock(SessionManager.class);
        costTracker = mock(CostTracker.class);
        permissionChecker = new DefaultPermissionChecker(properties);
        toolExecutionService = new DefaultToolExecutionService(
                toolRegistry, permissionChecker, new HookManager());
        mcpConnectionManager = mock(McpConnectionManager.class);
        queryRewriteService = mock(QueryRewriteService.class);
        traceRecorder = mock(TraceRecorder.class);
        approvalService = new ToolApprovalService(properties);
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
                mock(ChatMetrics.class),
                mock(SkillRegistry.class),
                mock(MemoryVectorService.class),
                queryRewriteService);
        ReflectionTestUtils.setField(engine, "traceRecorder", traceRecorder);
        ReflectionTestUtils.setField(engine, "approvalService", approvalService);

        when(sessionManager.getSession(7L, "s1")).thenReturn(Optional.of(
                new SessionManager.ConversationSession("s1", "session",
                        Instant.parse("2026-01-02T03:04:05Z"),
                        Instant.parse("2026-01-02T03:04:05Z"), 0)));
        when(sessionManager.getMessages(7L, "s1")).thenReturn(List.of());
        when(queryRewriteService.rewriteAndPersist(7L, "s1", "raw question"))
                .thenReturn(new QueryRewriteResult("raw question", null, false));
        when(chatModel.getOptions()).thenReturn(OpenAiChatOptions.builder().build());
        when(mcpConnectionManager.getToolCallbacks(7L)).thenReturn(List.of());
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static ChatResponse toolCallResponse(String... toolNames) {
        return toolCallResponseWithArgs("{\"path\":\"a.txt\"}", toolNames);
    }

    private static ChatResponse toolCallResponseWithArgs(String argsJson, String... toolNames) {
        List<AssistantMessage.ToolCall> calls = new ArrayList<>();
        for (int i = 0; i < toolNames.length; i++) {
            calls.add(new AssistantMessage.ToolCall(
                    "call-" + i, "function", toolNames[i], argsJson));
        }
        AssistantMessage message = AssistantMessage.builder()
                .content("")
                .toolCalls(calls)
                .build();
        return new ChatResponse(List.of(new Generation(message)));
    }

    private static String promptText(Prompt prompt) {
        return prompt.getInstructions().stream()
                .map(m -> {
                    String text = m.getText();
                    return text == null || text.isEmpty() ? String.valueOf(m) : text;
                })
                .collect(Collectors.joining("\n"));
    }

    private static RecordingSseEmitter.CapturedEvent waitForEvent(
            RecordingSseEmitter emitter, String name, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            for (RecordingSseEmitter.CapturedEvent event : emitter.events) {
                if (name.equals(event.name())) {
                    return event;
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("missing SSE event '" + name + "'; observed=" + emitter.names());
    }

    private List<Prompt> stubStreamingToolThenAnswer(String toolArgsJson) {
        List<Prompt> prompts = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        when(chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            synchronized (prompts) {
                prompts.add(prompt);
            }
            if (calls.incrementAndGet() == 1) {
                return Flux.just(toolCallResponseWithArgs(toolArgsJson, "probe_write"));
            }
            return Flux.just(textResponse("final answer"));
        });
        return prompts;
    }

    private List<Prompt> stubSyncToolThenAnswer(String toolArgsJson) {
        List<Prompt> prompts = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        when(chatModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            prompts.add(prompt);
            if (calls.incrementAndGet() == 1) {
                return toolCallResponseWithArgs(toolArgsJson, "probe_write");
            }
            return textResponse("final answer");
        });
        return prompts;
    }

    // -------------------------------------------------------------- streaming

    @Test
    void streamingApproveExecutesToolEmitsEventsAndSanitizesArguments() throws Exception {
        List<Prompt> prompts = stubStreamingToolThenAnswer(
                "{\"path\":\"a.txt\",\"password\":\"supersecret\",\"command\":\"echo hi\"}");
        RecordingSseEmitter emitter = new RecordingSseEmitter();

        engine.executeStream(7L, "raw question", "s1", emitter);

        RecordingSseEmitter.CapturedEvent approvalEvent =
                waitForEvent(emitter, "approval_required", 5000);
        JsonNode payload = MAPPER.readTree(approvalEvent.data());
        String approvalId = payload.get("approvalId").asText();
        assertThat(payload.get("toolName").asText()).isEqualTo("probe_write");
        assertThat(payload.get("category").asText()).isEqualTo("FILE_IO");
        assertThat(payload.get("sessionId").asText()).isEqualTo("s1");
        assertThat(payload.get("timeoutSeconds").asInt()).isEqualTo(60);
        assertThat(payload.get("arguments").get("password").asText()).isEqualTo("***");
        assertThat(payload.get("arguments").get("path").asText()).isEqualTo("a.txt");
        assertThat(approvalEvent.data()).doesNotContain("supersecret");
        assertThat(payload.has("message")).isTrue();

        ToolApprovalService.DecideResult decision = approvalService.decide(approvalId, 7L, "approve");
        assertThat(decision.outcome()).isEqualTo(ToolApprovalService.DecisionOutcome.RESOLVED);

        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(emitter.normalCompletion).isTrue();
        assertThat(emitter.error).isNull();
        assertThat(probeExecutions.get()).isEqualTo(1);
        assertThat(prompts).hasSize(2);
        assertThat(promptText(prompts.get(1))).contains("probe-tool-ok");
        assertThat(emitter.names()).contains("approval_required", "approval_resolved", "done");
        JsonNode resolved = MAPPER.readTree(emitter.event("approval_resolved").data());
        assertThat(resolved.get("approvalId").asText()).isEqualTo(approvalId);
        assertThat(resolved.get("status").asText()).isEqualTo("APPROVED");
        assertThat(approvalService.pendingCount()).isZero();

        verify(traceRecorder, atLeastOnce()).record(
                eq("approval"), eq("request"), eq("pending"), anyLong(), anyMap());
        verify(traceRecorder, atLeastOnce()).record(
                eq("approval"), eq("decision"), eq("approved"), anyLong(), anyMap());
        ArgumentCaptor<Map<String, Object>> attrs = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder, atLeastOnce()).record(
                eq("approval"), anyString(), anyString(), anyLong(), attrs.capture());
        assertThat(attrs.getAllValues().toString()).doesNotContain("supersecret");
    }

    @Test
    void streamingDenyDoesNotExecuteAndModelReceivesDenial() throws Exception {
        List<Prompt> prompts = stubStreamingToolThenAnswer("{\"path\":\"a.txt\"}");
        RecordingSseEmitter emitter = new RecordingSseEmitter();

        engine.executeStream(7L, "raw question", "s1", emitter);
        JsonNode payload = MAPPER.readTree(
                waitForEvent(emitter, "approval_required", 5000).data());
        approvalService.decide(payload.get("approvalId").asText(), 7L, "deny");

        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(emitter.normalCompletion).isTrue();
        assertThat(probeExecutions.get()).isZero();
        assertThat(prompts).hasSize(2);
        assertThat(promptText(prompts.get(1))).contains("用户拒绝执行工具 'probe_write'");
        JsonNode resolved = MAPPER.readTree(emitter.event("approval_resolved").data());
        assertThat(resolved.get("status").asText()).isEqualTo("DENIED");
        assertThat(approvalService.pendingCount()).isZero();
        verify(traceRecorder, atLeastOnce()).record(
                eq("approval"), eq("decision"), eq("denied"), anyLong(), anyMap());
    }

    @Test
    void streamingTimeoutDeniesWithoutExecutingAndModelContinues() throws Exception {
        properties.getApproval().setTimeoutSeconds(1);
        List<Prompt> prompts = stubStreamingToolThenAnswer("{\"path\":\"a.txt\"}");
        RecordingSseEmitter emitter = new RecordingSseEmitter();

        engine.executeStream(7L, "raw question", "s1", emitter);
        waitForEvent(emitter, "approval_required", 5000);
        assertThat(emitter.await(6, TimeUnit.SECONDS)).isTrue();

        assertThat(emitter.normalCompletion).isTrue();
        assertThat(probeExecutions.get()).isZero();
        assertThat(prompts).hasSize(2);
        assertThat(promptText(prompts.get(1))).contains("审批超时").contains("probe_write");
        JsonNode resolved = MAPPER.readTree(emitter.event("approval_resolved").data());
        assertThat(resolved.get("status").asText()).isEqualTo("TIMEOUT");
        assertThat(approvalService.pendingCount()).isZero();
        verify(traceRecorder, atLeastOnce()).record(
                eq("approval"), eq("decision"), eq("timeout"), anyLong(), anyMap());
    }

    @Test
    void streamingCancelWhileWaitingApprovalWakesWaiterAndCleansUp() throws Exception {
        properties.getApproval().setTimeoutSeconds(10);
        stubStreamingToolThenAnswer("{\"path\":\"a.txt\"}");
        RecordingSseEmitter emitter = new RecordingSseEmitter();

        engine.executeStream(7L, "raw question", "s1", emitter);
        waitForEvent(emitter, "approval_required", 5000);

        long start = System.currentTimeMillis();
        assertThat(engine.cancelStream(7L, "s1")).isTrue();
        assertThat(emitter.await(3, TimeUnit.SECONDS)).isTrue();
        long elapsed = System.currentTimeMillis() - start;

        assertThat(elapsed).isLessThan(2500L);
        assertThat(emitter.normalCompletion).isTrue();
        assertThat(emitter.names()).contains("approval_required", "cancelled");
        assertThat(probeExecutions.get()).isZero();
        assertThat(approvalService.pendingCount()).isZero();
        assertThat(approvalService.cancelByRun("no-such-run")).isZero();
    }

    // ------------------------------------------------------------------- sync

    @Test
    void syncEndpointDeniesApprovalRequiredToolByDefault() {
        List<Prompt> prompts = stubSyncToolThenAnswer("{\"path\":\"a.txt\"}");

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isTrue();
        assertThat(result.response()).isEqualTo("final answer");
        assertThat(probeExecutions.get()).isZero();
        assertThat(prompts).hasSize(2);
        assertThat(promptText(prompts.get(1)))
                .contains("同步对话接口")
                .contains("默认拒绝")
                .contains("probe_write");
        verify(traceRecorder, atLeastOnce()).record(
                eq("approval"), eq("decision"), eq("denied"), anyLong(), anyMap());
    }

    @Test
    void syncAutoApproveMustBeExplicitlyEnabled() {
        properties.getApproval().setSyncAutoApprove(true);
        List<Prompt> prompts = stubSyncToolThenAnswer("{\"path\":\"a.txt\"}");

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isTrue();
        assertThat(probeExecutions.get()).isEqualTo(1);
        assertThat(prompts).hasSize(2);
        assertThat(promptText(prompts.get(1))).contains("probe-tool-ok");
        verify(traceRecorder, atLeastOnce()).record(
                eq("approval"), eq("decision"), eq("approved"), anyLong(), anyMap());
    }

    @Test
    void approvalPathStillRespectsMaxToolCallsBudget() {
        properties.getApproval().setSyncAutoApprove(true);
        properties.setMaxToolCalls(1);
        properties.setMaxTurns(5);
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(toolCallResponse("probe_write", "probe_write"));

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isFalse();
        assertThat(result.error()).contains("max-tool-calls=1");
        assertThat(probeExecutions.get()).isEqualTo(1);
        org.mockito.Mockito.verify(chatModel, org.mockito.Mockito.times(1)).call(any(Prompt.class));
    }

    private static final class ProbeWriteTool extends AbstractTool {
        private final AtomicInteger executions;

        ProbeWriteTool(AtomicInteger executions) {
            super("probe_write", "probe write tool", ToolCategory.FILE_IO, false);
            this.executions = executions;
        }

        @Override
        protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context) {
            executions.incrementAndGet();
            return ToolResult.success("probe-tool-ok");
        }
    }
}
