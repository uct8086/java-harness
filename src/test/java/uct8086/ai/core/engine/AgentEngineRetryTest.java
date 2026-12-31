package uct8086.ai.core.engine;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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
import uct8086.ai.metrics.HarnessObservabilityMetrics;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.skills.service.SkillRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies model-call retry semantics wired through {@link HarnessToolCallingAdvisor}:
 * sync/stream retry retryable errors with bounded attempts, non-retryable errors are not
 * retried, streaming retries only before any output is emitted, and cancellation stops
 * retries (including during retry backoff).
 */
class AgentEngineRetryTest {

    private ChatModel chatModel;
    private ToolRegistry toolRegistry;
    private ToolExecutionService toolExecutionService;
    private SessionManager sessionManager;
    private CostTracker costTracker;
    private PermissionChecker permissionChecker;
    private HarnessProperties properties;
    private McpConnectionManager mcpConnectionManager;
    private QueryRewriteService queryRewriteService;
    private AgentEngine engine;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        properties.getSkills().setEnabled(false);
        properties.setSystemPrompt("BASE PROMPT");
        properties.setRetryEnabled(true);
        properties.setMaxRetries(2);
        properties.setRetryDelayMs(0);
        chatModel = mock(ChatModel.class);
        toolRegistry = mock(ToolRegistry.class);
        toolExecutionService = mock(ToolExecutionService.class);
        sessionManager = mock(SessionManager.class);
        costTracker = mock(CostTracker.class);
        permissionChecker = mock(PermissionChecker.class);
        mcpConnectionManager = mock(McpConnectionManager.class);
        queryRewriteService = mock(QueryRewriteService.class);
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
        ReflectionTestUtils.setField(engine, "traceRecorder", mock(TraceRecorder.class));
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
        when(toolRegistry.getAll()).thenReturn(List.of());
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    @Test
    void syncRetriesRetryableErrorThenSucceeds() {
        when(chatModel.call(any(Prompt.class)))
                .thenThrow(new RuntimeException("429 Too Many Requests"))
                .thenReturn(textResponse("ok"));

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isTrue();
        assertThat(result.response()).isEqualTo("ok");
        verify(chatModel, times(2)).call(any(Prompt.class));
        verify(costTracker, times(1)).record(any(), any(), any());
    }

    @Test
    void syncRetrySuccessRecordsModelRetryMetric() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ReflectionTestUtils.setField(engine, "observabilityMetrics",
                new HarnessObservabilityMetrics(registry));
        when(chatModel.call(any(Prompt.class)))
                .thenThrow(new RuntimeException("429 Too Many Requests"))
                .thenReturn(textResponse("ok"));

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isTrue();
        assertThat(registry.get("uct8086.agent.model_retries")
                .tag("outcome", "success").counter().count()).isEqualTo(1.0);
    }

    @Test
    void syncExhaustedRetriesRecordExhaustedMetric() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ReflectionTestUtils.setField(engine, "observabilityMetrics",
                new HarnessObservabilityMetrics(registry));
        when(chatModel.call(any(Prompt.class)))
                .thenThrow(new RuntimeException("503 Service Unavailable"));

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isFalse();
        assertThat(registry.get("uct8086.agent.model_retries")
                .tag("outcome", "exhausted").counter().count()).isEqualTo(1.0);
    }

    @Test
    void syncNonRetryableErrorRecordsNotRetryableMetric() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ReflectionTestUtils.setField(engine, "observabilityMetrics",
                new HarnessObservabilityMetrics(registry));
        when(chatModel.call(any(Prompt.class)))
                .thenThrow(new RuntimeException("model down"));

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isFalse();
        assertThat(registry.get("uct8086.agent.model_retries")
                .tag("outcome", "not_retryable").counter().count()).isEqualTo(1.0);
    }

    @Test
    void syncExhaustsMaxRetriesThenFails() {
        when(chatModel.call(any(Prompt.class)))
                .thenThrow(new RuntimeException("503 Service Unavailable"));

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isFalse();
        assertThat(result.error()).contains("503 Service Unavailable");
        verify(chatModel, times(3)).call(any(Prompt.class));
    }

    @Test
    void syncDoesNotRetryNonRetryableError() {
        when(chatModel.call(any(Prompt.class)))
                .thenThrow(new RuntimeException("model down"));

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isFalse();
        verify(chatModel, times(1)).call(any(Prompt.class));
    }

    @Test
    void syncCancellationDoesNotRetry() {
        when(chatModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            engine.cancelStream(7L, "s1");
            throw new RuntimeException("429 Too Many Requests");
        });

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isFalse();
        assertThat(result.error()).isEqualTo("已停止生成");
        verify(chatModel, times(1)).call(any(Prompt.class));
    }

    @Test
    void streamRetriesBeforeAnyOutputThenSucceeds() throws Exception {
        when(chatModel.stream(any(Prompt.class)))
                .thenReturn(Flux.error(new RuntimeException("503 Service Unavailable")))
                .thenReturn(Flux.just(textResponse("ok")));

        RecordingSseEmitter emitter = new RecordingSseEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);

        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(emitter.normalCompletion).isTrue();
        assertThat(emitter.error).isNull();
        verify(chatModel, times(2)).stream(any(Prompt.class));
        assertThat(emitter.names()).contains("token", "done").doesNotContain("error");
        assertThat(emitter.events("token")).anyMatch(e -> e.data().contains("ok"));
    }

    @Test
    void streamDoesNotRetryAfterOutputWasEmitted() throws Exception {
        when(chatModel.stream(any(Prompt.class))).thenReturn(Flux.concat(
                Flux.just(textResponse("partial")),
                Flux.error(new RuntimeException("503 Service Unavailable"))));

        RecordingSseEmitter emitter = new RecordingSseEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);

        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();
        verify(chatModel, times(1)).stream(any(Prompt.class));
        assertThat(emitter.event("error")).isNotNull();
        assertThat(emitter.names()).doesNotContain("done");
    }

    @Test
    void streamCancellationDuringBackoffStopsFurtherRetries() throws Exception {
        properties.setRetryDelayMs(300);
        CountDownLatch firstAttempt = new CountDownLatch(1);
        AtomicInteger attempts = new AtomicInteger();
        when(chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
            attempts.incrementAndGet();
            firstAttempt.countDown();
            return Flux.error(new RuntimeException("503 Service Unavailable"));
        });

        RecordingSseEmitter emitter = new RecordingSseEmitter();
        engine.executeStream(7L, "raw question", "s1", emitter);
        assertThat(firstAttempt.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(50);
        assertThat(engine.cancelStream(7L, "s1")).isTrue();
        assertThat(emitter.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(500);

        assertThat(attempts.get()).isEqualTo(1);
        assertThat(emitter.names()).contains("cancelled").doesNotContain("done");
    }
}
