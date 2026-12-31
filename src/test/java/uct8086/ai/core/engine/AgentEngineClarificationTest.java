package uct8086.ai.core.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.context.ApplicationContext;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.common.model.ConversationState.PendingClarify;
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
import uct8086.ai.skills.service.SkillRegistry;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Verifies the AgentEngine clarification short-circuit for both the synchronous
 * {@code execute} path and the SSE {@code executeStream} path: the model/RAG/tools are
 * never touched, the clarification is persisted as an assistant message, and the
 * structured clarification is returned (sync) or emitted as an SSE event (stream).
 */
class AgentEngineClarificationTest {

    private static final String QUESTION = "请问你想咨询哪一项的申请流程？例如年假、病假等。";
    private static final String REASON = "missing_context";
    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();

    private ChatModel chatModel;
    private ToolRegistry toolRegistry;
    private ToolExecutionService toolExecutionService;
    private PromptAssembler promptAssembler;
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
    private AgentEngine engine;

    @BeforeEach
    void setUp() {
        chatModel = mock(ChatModel.class);
        toolRegistry = mock(ToolRegistry.class);
        toolExecutionService = mock(ToolExecutionService.class);
        promptAssembler = mock(PromptAssembler.class);
        sessionManager = mock(SessionManager.class);
        costTracker = mock(CostTracker.class);
        permissionChecker = mock(PermissionChecker.class);
        properties = new HarnessProperties();
        applicationContext = mock(ApplicationContext.class);
        mcpConnectionManager = mock(McpConnectionManager.class);
        chatMetrics = mock(ChatMetrics.class);
        skillRegistry = mock(SkillRegistry.class);
        memoryVectorService = mock(MemoryVectorService.class);
        queryRewriteService = mock(QueryRewriteService.class);
        engine = new AgentEngine(
                chatModel,
                toolRegistry,
                toolExecutionService,
                promptAssembler,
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
        when(sessionManager.getSession(7L, "s1")).thenReturn(Optional.of(
                new SessionManager.ConversationSession("s1", "session",
                        Instant.parse("2026-01-02T03:04:05Z"),
                        Instant.parse("2026-01-02T03:04:05Z"), 0)));
        when(permissionChecker.getMode()).thenReturn(PermissionMode.DEFAULT);
    }

    private void stubClarification() {
        ConversationState state = new ConversationState(
                ConversationState.CURRENT_SCHEMA_VERSION,
                null,
                "apply_flow",
                Map.of(),
                List.of(),
                new PendingClarify(QUESTION, REASON, Instant.parse("2026-01-02T03:04:05Z")),
                Instant.parse("2026-01-02T03:04:05Z"));
        when(queryRewriteService.rewriteAndPersist(7L, "s1", "怎么申请？"))
                .thenReturn(new QueryRewriteResult("怎么申请？", state, false));
    }

    @Test
    void clarificationShortCircuitsSyncExecutionWithoutModelRagOrTools() {
        stubClarification();

        AgentLoopResult result = engine.execute(7L, "怎么申请？", "s1");

        assertThat(result.success()).isTrue();
        assertThat(result.error()).isNull();
        assertThat(result.response()).isEqualTo(QUESTION);
        assertThat(result.turns()).isZero();
        assertThat(result.toolCalls()).isEmpty();
        assertThat(result.tokenUsage().inputTokens()).isZero();
        assertThat(result.tokenUsage().outputTokens()).isZero();
        assertThat(result.tokenUsage().totalTokens()).isZero();
        assertThat(result.tokenUsage().cost()).isZero();
        assertThat(result.pendingClarify()).isNotNull();
        assertThat(result.pendingClarify().question()).isEqualTo(QUESTION);
        assertThat(result.pendingClarify().reason()).isEqualTo(REASON);
        assertThat(result.pendingClarify().options()).isEmpty();
        assertThat(result.citations()).isEmpty();

        verify(queryRewriteService).rewriteAndPersist(7L, "s1", "怎么申请？");
        verifyNoInteractions(chatModel, promptAssembler, memoryVectorService, toolRegistry,
                toolExecutionService, mcpConnectionManager, chatMetrics);
        verify(costTracker, never()).record(anyLong(), anyString(), any(TokenUsage.class));

        InOrder inOrder = inOrder(sessionManager);
        inOrder.verify(sessionManager).addMessage(7L, "s1", AgentMessage.user("怎么申请？"));
        inOrder.verify(sessionManager).addMessage(7L, "s1", AgentMessage.assistant(QUESTION));
        verify(sessionManager, times(2)).addMessage(anyLong(), anyString(), any(AgentMessage.class));
    }

    @Test
    void clarificationShortCircuitsStreamWithClarificationEventAndNoModelCall() throws Exception {
        stubClarification();
        RecordingEmitter emitter = new RecordingEmitter();

        engine.executeStream(7L, "怎么申请？", "s1", emitter);

        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(emitter.normalCompletion).isTrue();
        assertThat(emitter.error).isNull();
        assertThat(emitter.events).extracting(CapturedEvent::name)
                .containsExactly("session", "clarification", "done");

        CapturedEvent clarification = emitter.event("clarification");
        JsonNode clarifyJson = MAPPER.readTree(clarification.data());
        assertThat(clarifyJson.get("question").asText()).isEqualTo(QUESTION);
        assertThat(clarifyJson.get("reason").asText()).isEqualTo(REASON);
        assertThat(clarifyJson.get("options").isArray()).isTrue();
        assertThat(clarifyJson.get("options").size()).isZero();

        JsonNode doneJson = MAPPER.readTree(emitter.event("done").data());
        assertThat(doneJson.get("sessionId").asText()).isEqualTo("s1");
        assertThat(doneJson.get("inputTokens").asLong()).isZero();
        assertThat(doneJson.get("outputTokens").asLong()).isZero();
        assertThat(doneJson.get("totalTokens").asLong()).isZero();
        assertThat(doneJson.get("cost").asDouble()).isZero();
        assertThat(doneJson.get("citations").isArray()).isTrue();
        assertThat(doneJson.get("citations").size()).isZero();

        verifyNoInteractions(chatModel, promptAssembler, memoryVectorService, toolRegistry,
                toolExecutionService, mcpConnectionManager, chatMetrics);
        verify(costTracker, never()).record(anyLong(), anyString(), any(TokenUsage.class));

        InOrder inOrder = inOrder(sessionManager);
        inOrder.verify(sessionManager).addMessage(7L, "s1", AgentMessage.user("怎么申请？"));
        inOrder.verify(sessionManager).addMessage(7L, "s1", AgentMessage.assistant(QUESTION));
        verify(sessionManager, times(2)).addMessage(anyLong(), anyString(), any(AgentMessage.class));
    }

    private record CapturedEvent(String name, String data) {
    }

    /**
     * Test emitter that records the SSE events instead of writing to an HTTP response.
     * The builder's parts are either text lines ({@code event:...}, {@code data:...})
     * or raw objects (maps, serialized to JSON here as the MVC message converter would).
     */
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
