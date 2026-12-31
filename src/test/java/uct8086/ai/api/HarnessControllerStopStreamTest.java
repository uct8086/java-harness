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

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP contract tests for {@code POST /api/chat/stream/stop}: authenticated user,
 * idempotent stopped flag, and 400 on blank sessionId.
 */
class HarnessControllerStopStreamTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();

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
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        AuthUserPrincipal principal = new AuthUserPrincipal(7L, "tester", "Tester", List.of("USER"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void stopReturnsTrueWhenActiveRunWasCancelled() throws Exception {
        when(agentEngine.cancelStream(7L, "s1")).thenReturn(true);

        mockMvc.perform(post("/api/chat/stream/stop")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(Map.of("sessionId", "s1"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stopped").value(true))
                .andExpect(jsonPath("$.sessionId").value("s1"));

        verify(agentEngine).cancelStream(7L, "s1");
    }

    @Test
    void stopReturnsFalseWhenNothingWasActive() throws Exception {
        when(agentEngine.cancelStream(7L, "s2")).thenReturn(false);

        mockMvc.perform(post("/api/chat/stream/stop")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(Map.of("sessionId", " s2 "))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stopped").value(false))
                .andExpect(jsonPath("$.sessionId").value("s2"));

        verify(agentEngine).cancelStream(7L, "s2");
    }

    @Test
    void blankSessionIdReturns400BadRequest() throws Exception {
        for (String body : List.of(
                "{\"sessionId\":\"\"}",
                "{\"sessionId\":\"   \"}",
                "{}")) {
            mockMvc.perform(post("/api/chat/stream/stop")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("bad_request"))
                    .andExpect(jsonPath("$.message").value("sessionId 不能为空"));
        }
        verifyNoInteractions(agentEngine);
    }
}
