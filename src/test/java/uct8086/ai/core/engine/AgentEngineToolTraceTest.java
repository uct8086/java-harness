package uct8086.ai.core.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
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
import uct8086.ai.observability.DefaultTraceRecorder;
import uct8086.ai.observability.TraceContext;
import uct8086.ai.observability.TraceContextHolder;
import uct8086.ai.observability.TraceEventEntity;
import uct8086.ai.observability.TraceEventMapper;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.skills.service.SkillRegistry;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies {@code AgentEngine.buildToolCallbacks} captures the current request trace
 * context and wraps custom Harness tools (and MCP callbacks) so tool-side trace events
 * share the parent request trace/user/session, and tool invocations are counted by a
 * shared {@link AgentLoopStats}.
 */
class AgentEngineToolTraceTest {

    private HarnessProperties properties;
    private ChatModel chatModel;
    private ToolRegistry toolRegistry;
    private ToolExecutionService toolExecutionService;
    private McpConnectionManager mcpConnectionManager;
    private AgentEngine engine;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        chatModel = mock(ChatModel.class);
        toolRegistry = mock(ToolRegistry.class);
        toolExecutionService = mock(ToolExecutionService.class);
        mcpConnectionManager = mock(McpConnectionManager.class);
        engine = new AgentEngine(
                chatModel,
                toolRegistry,
                toolExecutionService,
                mock(PromptAssembler.class),
                mock(SessionManager.class),
                mock(CostTracker.class),
                mock(PermissionChecker.class),
                properties,
                mock(ApplicationContext.class),
                mcpConnectionManager,
                mock(ChatMetrics.class),
                mock(SkillRegistry.class),
                mock(MemoryVectorService.class),
                mock(QueryRewriteService.class));
    }

    @AfterEach
    void tearDown() {
        TraceContextHolder.clear();
    }

    @Test
    void buildToolCallbacksCapturesRequestTraceAndCountsToolInvocations() throws Exception {
        HarnessTool tool = mock(HarnessTool.class);
        when(tool.getName()).thenReturn("knowledge_search");
        when(tool.getDescription()).thenReturn("search knowledge");
        when(toolRegistry.getAll()).thenReturn(List.of(tool));
        when(mcpConnectionManager.getToolCallbacks(7L)).thenReturn(List.of());

        TraceEventMapper mapper = mock(TraceEventMapper.class);
        TraceRecorder recorder = new DefaultTraceRecorder(mapper, properties, new ObjectMapper());
        AtomicReference<TraceContext> observedContext = new AtomicReference<>();
        when(toolExecutionService.execute(eq("knowledge_search"), any(), any())).thenAnswer(invocation -> {
            observedContext.set(TraceContextHolder.get());
            recorder.record("knowledge_tool.search", "knowledge_search", "ok", 3L,
                    Map.of("query", "x"));
            return ToolResult.success("ok");
        });

        TraceContext parent = new TraceContext("parent-trace", 7L, "sess-1", "root-span");
        TraceContextHolder.start(parent);
        AgentLoopStats stats = new AgentLoopStats();
        ToolCallback[] callbacks;
        try {
            callbacks = ReflectionTestUtils.invokeMethod(engine, "buildToolCallbacks",
                    7L, new ToolExecutionContext("sess-1", null, PermissionMode.DEFAULT),
                    Set.of(), stats);
        } finally {
            TraceContextHolder.clear();
        }
        assertThat(callbacks).isNotNull().hasSize(1);

        AtomicReference<String> result = new AtomicReference<>();
        AtomicReference<TraceContext> afterContext = new AtomicReference<>(parent);
        AtomicReference<String> afterMdcTrace = new AtomicReference<>("unset");
        Thread worker = new Thread(() -> {
            TraceContextHolder.clear();
            try {
                result.set(callbacks[0].call("{\"query\":\"x\"}"));
                afterContext.set(TraceContextHolder.get());
                afterMdcTrace.set(org.slf4j.MDC.get("traceId"));
            } finally {
                TraceContextHolder.clear();
            }
        });
        worker.start();
        worker.join(5000);

        assertThat(result.get()).isEqualTo("ok");
        assertThat(observedContext.get()).isEqualTo(parent);
        assertThat(afterContext.get()).isNull();
        assertThat(afterMdcTrace.get()).isNull();
        assertThat(stats.toolCalls()).isEqualTo(1);

        ArgumentCaptor<TraceEventEntity> captor = ArgumentCaptor.forClass(TraceEventEntity.class);
        verify(mapper).insert(captor.capture());
        TraceEventEntity event = captor.getValue();
        assertThat(event.getTraceId()).isEqualTo("parent-trace");
        assertThat(event.getUserId()).isEqualTo(7L);
        assertThat(event.getSessionId()).isEqualTo("sess-1");
        assertThat(event.getStage()).isEqualTo("knowledge_tool.search");
    }

    @Test
    void mcpCallbacksAreAlsoWrappedWithParentTraceAndCounted() {
        when(toolRegistry.getAll()).thenReturn(List.of());
        org.springframework.ai.tool.ToolCallback mcp = mock(org.springframework.ai.tool.ToolCallback.class);
        when(mcp.getToolDefinition()).thenReturn(org.springframework.ai.tool.definition.ToolDefinition.builder()
                .name("mcp_demo").description("demo").inputSchema("{}").build());
        when(mcp.call(anyString())).thenAnswer(invocation -> {
            assertThat(TraceContextHolder.traceId()).isEqualTo("parent-mcp");
            return "mcp-result";
        });
        when(mcpConnectionManager.getToolCallbacks(7L)).thenReturn(List.of(mcp));

        TraceContext parent = new TraceContext("parent-mcp", 7L, "sess-mcp", "root");
        TraceContextHolder.start(parent);
        AgentLoopStats stats = new AgentLoopStats();
        ToolCallback[] callbacks;
        try {
            callbacks = ReflectionTestUtils.invokeMethod(engine, "buildToolCallbacks",
                    7L, new ToolExecutionContext("sess-mcp", null, PermissionMode.AUTO),
                    Set.of(), stats);
        } finally {
            TraceContextHolder.clear();
        }
        assertThat(callbacks).isNotNull().hasSize(1);
        assertThat(callbacks[0].call("{}")).isEqualTo("mcp-result");
        assertThat(stats.toolCalls()).isEqualTo(1);
        assertThat(TraceContextHolder.current()).isEmpty();
    }
}
