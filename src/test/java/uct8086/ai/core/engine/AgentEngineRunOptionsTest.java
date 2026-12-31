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
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.ApplicationContext;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.coordinator.model.AgentScope;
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
import uct8086.ai.skills.service.SkillRegistry;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P2-A: per-run model/temperature/system-prompt-suffix overrides on AgentEngine. */
class AgentEngineRunOptionsTest {

    private HarnessProperties properties;
    private SessionManager sessionManager;
    private PermissionChecker permissionChecker;
    private QueryRewriteService queryRewriteService;
    private ChatModel chatModel;
    private ToolRegistry toolRegistry;
    private ToolExecutionService toolExecutionService;
    private McpConnectionManager mcpConnectionManager;
    private AgentEngine engine;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        properties.setSystemPrompt("BASE PROMPT");
        properties.setModel("base-model");
        properties.setTemperature(0.3);
        properties.getSkills().setEnabled(false);
        chatModel = mock(ChatModel.class);
        toolRegistry = mock(ToolRegistry.class);
        toolExecutionService = mock(ToolExecutionService.class);
        sessionManager = mock(SessionManager.class);
        permissionChecker = mock(PermissionChecker.class);
        queryRewriteService = mock(QueryRewriteService.class);
        mcpConnectionManager = mock(McpConnectionManager.class);
        engine = new AgentEngine(
                chatModel,
                toolRegistry,
                toolExecutionService,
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

    private void stubTurn(AtomicReference<Prompt> capturedPrompt) {
        HarnessTool tool = mock(HarnessTool.class);
        when(tool.getName()).thenReturn("probe");
        when(tool.getDescription()).thenReturn("probe tool");
        when(toolRegistry.getAll()).thenReturn(List.of(tool));
        when(mcpConnectionManager.getToolCallbacks(7L)).thenReturn(List.of());
        when(sessionManager.getSession(7L, "s1")).thenReturn(Optional.of(
                new SessionManager.ConversationSession("s1", "session",
                        Instant.parse("2026-01-02T03:04:05Z"),
                        Instant.parse("2026-01-02T03:04:05Z"), 0)));
        when(permissionChecker.getMode()).thenReturn(PermissionMode.DEFAULT);
        when(queryRewriteService.rewriteAndPersist(7L, "s1", "raw question"))
                .thenReturn(new QueryRewriteResult("resolved question", null, false));
        when(sessionManager.getMessages(7L, "s1")).thenReturn(List.of());
        when(chatModel.getOptions()).thenReturn(OpenAiChatOptions.builder().build());
        when(chatModel.call(any(Prompt.class))).thenAnswer(inv -> {
            capturedPrompt.set(inv.getArgument(0));
            return new ChatResponse(List.of(new Generation(new AssistantMessage("answer"))));
        });
        when(toolExecutionService.execute(eq("probe"), any(), any()))
                .thenReturn(ToolResult.success("ok"));
    }

    @Test
    void runOverridesApplyModelTemperatureAndPromptSuffixWithoutGlobalMutation() {
        AtomicReference<Prompt> capturedPrompt = new AtomicReference<>();
        stubTurn(capturedPrompt);

        AgentLoopResult result = engine.execute(7L, "raw question", "s1", null,
                AgentScope.MAIN, null, 0, "main", null,
                AgentRunOptions.of("override-model", 0.25, "Always cite sources."));

        assertThat(result.success()).isTrue();
        Prompt prompt = capturedPrompt.get();
        OpenAiChatOptions options = (OpenAiChatOptions) prompt.getOptions();
        assertThat(options.getModel()).isEqualTo("override-model");
        assertThat(options.getTemperature()).isEqualTo(0.25);
        assertThat(prompt.getSystemMessage().getText())
                .contains("BASE PROMPT")
                .contains("System Prompt Suffix")
                .contains("Always cite sources.");
        // Global configuration stays untouched for other concurrent runs.
        assertThat(properties.getModel()).isEqualTo("base-model");
        assertThat(properties.getTemperature()).isEqualTo(0.3);
        verify(chatModel).call(any(Prompt.class));
    }

    @Test
    void defaultExecuteWithoutOverridesKeepsConfiguredModelTemperatureAndPrompt() {
        AtomicReference<Prompt> capturedPrompt = new AtomicReference<>();
        stubTurn(capturedPrompt);

        AgentLoopResult result = engine.execute(7L, "raw question", "s1");

        assertThat(result.success()).isTrue();
        Prompt prompt = capturedPrompt.get();
        OpenAiChatOptions options = (OpenAiChatOptions) prompt.getOptions();
        assertThat(options.getModel()).isEqualTo("base-model");
        assertThat(options.getTemperature()).isEqualTo(0.3);
        assertThat(prompt.getSystemMessage().getText())
                .contains("BASE PROMPT")
                .doesNotContain("System Prompt Suffix");
    }
}
