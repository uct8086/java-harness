package uct8086.ai.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import uct8086.ai.auth.entity.AuthUserPrincipal;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.core.engine.AgentEngine;
import uct8086.ai.core.engine.AgentLoopResult;
import uct8086.ai.core.permission.PermissionChecker;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.core.tool.ToolRegistry;
import uct8086.ai.mcp.service.McpClientService;
import uct8086.ai.mcp.config.McpConfigManager;
import uct8086.ai.mcp.service.McpConnectionManager;
import uct8086.ai.memory.service.MemoryConsolidationService;
import uct8086.ai.memory.service.MemoryMaintenanceService;
import uct8086.ai.memory.service.MemoryService;
import uct8086.ai.memory.persistence.MemoryStore;
import uct8086.ai.skills.service.SkillRegistry;
import uct8086.ai.tasks.TaskManager;

import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies the HTTP response contract of {@code /api/chat} and
 * {@code /api/chat-with-context}: the clarification result serializes the structured
 * {@code pendingClarify} field while keeping the original fields unchanged.
 */
class HarnessControllerClarificationTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();
    private static final String QUESTION = "请问你想咨询哪一项的申请流程？例如年假、病假等。";
    private static final String REASON = "missing_context";

    private AgentEngine agentEngine;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        agentEngine = mock(AgentEngine.class);
        HarnessController controller = new HarnessController(
                agentEngine,
                mock(ToolRegistry.class),
                mock(SessionManager.class),
                mock(CostTracker.class),
                mock(PermissionChecker.class),
                mock(SkillRegistry.class),
                mock(MemoryStore.class),
                mock(MemoryService.class),
                mock(MemoryConsolidationService.class),
                mock(MemoryMaintenanceService.class),
                mock(TaskManager.class),
                mock(McpClientService.class),
                mock(McpConfigManager.class),
                mock(McpConnectionManager.class));
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

        AuthUserPrincipal principal = new AuthUserPrincipal(7L, "tester", "Tester", List.of("USER"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void chatReturnsPendingClarifyWithOriginalFieldsUnchanged() throws Exception {
        when(agentEngine.execute(7L, "怎么申请？", "s1"))
                .thenReturn(AgentLoopResult.clarification(QUESTION, REASON, List.of()));

        mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(
                                Map.of("prompt", "怎么申请？", "sessionId", "s1"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.response").value(QUESTION))
                .andExpect(jsonPath("$.turns").value(0))
                .andExpect(jsonPath("$.toolCalls").isArray())
                .andExpect(jsonPath("$.toolCalls").isEmpty())
                .andExpect(jsonPath("$.tokenUsage.inputTokens").value(0))
                .andExpect(jsonPath("$.tokenUsage.outputTokens").value(0))
                .andExpect(jsonPath("$.tokenUsage.totalTokens").value(0))
                .andExpect(jsonPath("$.tokenUsage.cost").value(0.0))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.error").value(nullValue()))
                .andExpect(jsonPath("$.pendingClarify.question").value(QUESTION))
                .andExpect(jsonPath("$.pendingClarify.reason").value(REASON))
                .andExpect(jsonPath("$.pendingClarify.options").isArray())
                .andExpect(jsonPath("$.pendingClarify.options").isEmpty());
    }

    @Test
    void chatWithContextAlsoReturnsPendingClarify() throws Exception {
        when(agentEngine.execute(7L, "怎么申请？", "s1", "ctx"))
                .thenReturn(AgentLoopResult.clarification(QUESTION, REASON, List.of("年假", "病假")));

        mockMvc.perform(post("/api/chat-with-context")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(Map.of(
                                "prompt", "怎么申请？",
                                "sessionId", "s1",
                                "additionalContext", "ctx"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.response").value(QUESTION))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.pendingClarify.question").value(QUESTION))
                .andExpect(jsonPath("$.pendingClarify.reason").value(REASON))
                .andExpect(jsonPath("$.pendingClarify.options[0]").value("年假"))
                .andExpect(jsonPath("$.pendingClarify.options[1]").value("病假"));
    }

    @Test
    void normalSuccessResponseKeepsOriginalFieldsAndNullPendingClarify() throws Exception {
        when(agentEngine.execute(7L, "公司年假有几天？", "s1"))
                .thenReturn(AgentLoopResult.success(
                        "公司年假有 10 天。", 2, List.of(),
                        uct8086.ai.common.model.TokenUsage.of(10, 5)));

        mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(
                                Map.of("prompt", "公司年假有几天？", "sessionId", "s1"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.response").value("公司年假有 10 天。"))
                .andExpect(jsonPath("$.turns").value(2))
                .andExpect(jsonPath("$.toolCalls").isArray())
                .andExpect(jsonPath("$.toolCalls").isEmpty())
                .andExpect(jsonPath("$.tokenUsage.inputTokens").value(10))
                .andExpect(jsonPath("$.tokenUsage.outputTokens").value(5))
                .andExpect(jsonPath("$.tokenUsage.totalTokens").value(15))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.error").value(nullValue()))
                .andExpect(jsonPath("$.pendingClarify").value(nullValue()));
    }
}
