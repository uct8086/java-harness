package uct8086.ai.core.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.ApplicationContext;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.coordinator.model.AgentScope;
import uct8086.ai.coordinator.model.OrchestrationMode;
import uct8086.ai.core.config.HarnessProperties;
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
import uct8086.ai.skills.service.SkillRegistry;

/**
 * Verifies P1 phase A depth propagation/exclusion in the engine: at max depth the
 * 'agent' tool is hidden from the tool callbacks + prompt excluded set, below the limit
 * it stays visible in SWARM mode, the ToolExecutionContext carries depth/agent name, and
 * an external (shared registry) cancellation signal short-circuits before the model call.
 */
class AgentEngineOrchestrationDepthTest {

    private HarnessProperties properties;
    private SessionManager sessionManager;
    private PermissionChecker permissionChecker;
    private QueryRewriteService queryRewriteService;
    private ChatModel chatModel;
    private ToolRegistry toolRegistry;
    private ToolExecutionService toolExecutionService;
    private McpConnectionManager mcpConnectionManager;
    private PromptAssembler promptAssembler;
    private AgentEngine engine;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        properties.setSystemPrompt(null);
        properties.getSkills().setEnabled(false);
        properties.getOrchestration().setMode(OrchestrationMode.SWARM);
        properties.getOrchestration().setMaxSubagentDepth(2);
        chatModel = mock(ChatModel.class);
        toolRegistry = mock(ToolRegistry.class);
        toolExecutionService = mock(ToolExecutionService.class);
        sessionManager = mock(SessionManager.class);
        permissionChecker = mock(PermissionChecker.class);
        queryRewriteService = mock(QueryRewriteService.class);
        mcpConnectionManager = mock(McpConnectionManager.class);
        promptAssembler = mock(PromptAssembler.class);
        when(promptAssembler.buildSystemPrompt(any(), anySet())).thenReturn("SYS");
        engine = new AgentEngine(
                chatModel,
                toolRegistry,
                toolExecutionService,
                promptAssembler,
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

    private AtomicReference<Prompt> stubTurn() {
        HarnessTool probe = mock(HarnessTool.class);
        when(probe.getName()).thenReturn("probe");
        when(probe.getDescription()).thenReturn("probe tool");
        HarnessTool agent = mock(HarnessTool.class);
        when(agent.getName()).thenReturn("agent");
        when(agent.getDescription()).thenReturn("agent tool");
        HarnessTool send = mock(HarnessTool.class);
        when(send.getName()).thenReturn("send_message");
        when(send.getDescription()).thenReturn("send tool");
        HarnessTool stop = mock(HarnessTool.class);
        when(stop.getName()).thenReturn("task_stop");
        when(stop.getDescription()).thenReturn("stop tool");
        when(toolRegistry.getAll()).thenReturn(List.of(probe, agent, send, stop));
        when(mcpConnectionManager.getToolCallbacks(7L)).thenReturn(List.of());
        when(sessionManager.getSession(7L, "s1")).thenReturn(Optional.of(
                new SessionManager.ConversationSession("s1", "session",
                        Instant.parse("2026-01-02T03:04:05Z"),
                        Instant.parse("2026-01-02T03:04:05Z"), 0)));
        when(permissionChecker.getMode()).thenReturn(PermissionMode.DEFAULT);
        when(sessionManager.getMessages(7L, "s1")).thenReturn(List.of());
        when(chatModel.getOptions()).thenReturn(OpenAiChatOptions.builder().build());
        AtomicReference<Prompt> capturedPrompt = new AtomicReference<>();
        when(chatModel.call(any(Prompt.class))).thenAnswer(inv -> {
            capturedPrompt.set(inv.getArgument(0));
            return new ChatResponse(List.of(new Generation(new AssistantMessage("answer"))));
        });
        when(toolExecutionService.execute(eq("probe"), any(), any()))
                .thenReturn(ToolResult.success("ok"));
        return capturedPrompt;
    }

    private static List<String> callbackNames(Prompt prompt) {
        ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
        return options.getToolCallbacks().stream().map(c -> c.getToolDefinition().name()).toList();
    }

    private ToolExecutionContext invokeProbe(Prompt prompt) {
        ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
        ToolCallback probeCallback = options.getToolCallbacks().stream()
                .filter(c -> "probe".equals(c.getToolDefinition().name()))
                .findFirst().orElseThrow();
        probeCallback.call("{}");
        ArgumentCaptor<ToolExecutionContext> ctxCaptor =
                ArgumentCaptor.forClass(ToolExecutionContext.class);
        verify(toolExecutionService).execute(eq("probe"), any(), ctxCaptor.capture());
        return ctxCaptor.getValue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void atMaxDepthAgentToolIsHiddenFromCallbacksAndPromptExcludedSet() {
        AtomicReference<Prompt> promptRef = stubTurn();

        AgentLoopResult result = engine.execute(7L, "raw question", "s1", "role prompt",
                AgentScope.SUBAGENT, null, 2, "deep", null);

        assertThat(result.success()).isTrue();
        assertThat(callbackNames(promptRef.get()))
                .contains("probe", "send_message", "task_stop")
                .doesNotContain("agent");
        ToolExecutionContext ctx = invokeProbe(promptRef.get());
        assertThat(ctx.agentDepth()).isEqualTo(2);
        assertThat(ctx.agentName()).isEqualTo("deep");

        ArgumentCaptor<Set<String>> excludedCaptor = ArgumentCaptor.forClass(Set.class);
        verify(promptAssembler).buildSystemPrompt(any(), excludedCaptor.capture());
        assertThat(excludedCaptor.getValue()).contains("agent")
                .doesNotContain("send_message", "task_stop");
    }

    @Test
    void belowMaxDepthAgentToolRemainsVisibleInSwarmMode() {
        AtomicReference<Prompt> promptRef = stubTurn();

        AgentLoopResult result = engine.execute(7L, "raw question", "s1", "role prompt",
                AgentScope.SUBAGENT, null, 1, "child", null);

        assertThat(result.success()).isTrue();
        assertThat(callbackNames(promptRef.get())).contains("agent", "probe");
        ToolExecutionContext ctx = invokeProbe(promptRef.get());
        assertThat(ctx.agentDepth()).isEqualTo(1);
        assertThat(ctx.agentName()).isEqualTo("child");
    }

    @Test
    void coordinatorSubagentStillExcludesOrchestrationTools() {
        properties.getOrchestration().setMode(OrchestrationMode.COORDINATOR);
        AtomicReference<Prompt> promptRef = stubTurn();

        AgentLoopResult result = engine.execute(7L, "raw question", "s1", "role prompt",
                AgentScope.SUBAGENT, null, 1, "child", null);

        assertThat(result.success()).isTrue();
        assertThat(callbackNames(promptRef.get())).containsExactly("probe");
    }

    @Test
    void externalCancellationSignalShortCircuitsBeforeModelCall() {
        stubTurn();

        AgentLoopResult result = engine.execute(7L, "raw question", "s1", "role prompt",
                AgentScope.SUBAGENT, null, 1, "child", () -> true);

        assertThat(result.success()).isFalse();
        assertThat(result.error()).contains("已停止生成");
        verify(chatModel, never()).call(any(Prompt.class));
    }
}
