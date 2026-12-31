package uct8086.ai.api;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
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
import uct8086.ai.vector.VectorBackfillService;
import uct8086.ai.vector.VectorRebuildResult;

import java.util.List;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class HarnessControllerVectorRebuildTest {

    private VectorBackfillService vectorBackfillService;
    private HarnessController controller;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        vectorBackfillService = mock(VectorBackfillService.class);
        controller = new HarnessController(
                mock(AgentEngine.class),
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
        ReflectionTestUtils.setField(controller, "vectorBackfillService", vectorBackfillService);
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
    void knowledgeRebuildEndpointDelegatesWithTenantAndOptions() throws Exception {
        when(vectorBackfillService.rebuildKnowledge(eq(7L), eq("docs"), eq(true), eq(true)))
                .thenReturn(new VectorRebuildResult(true, "knowledge_chunk", 7L, "docs",
                        true, true, 3, 0, 0, 0, 5L, List.of()));

        mockMvc.perform(post("/api/knowledge/vectors/rebuild")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"collection\":\"docs\",\"dryRun\":true,\"force\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.sourceType").value("knowledge_chunk"))
                .andExpect(jsonPath("$.dryRun").value(true))
                .andExpect(jsonPath("$.scanned").value(3));

        verify(vectorBackfillService).rebuildKnowledge(eq(7L), eq("docs"), eq(true), eq(true));
    }

    @Test
    void memoryRebuildEndpointDelegatesAndMissingServiceFailsOpen() throws Exception {
        when(vectorBackfillService.rebuildMemory(eq(7L), eq(false), eq(false)))
                .thenReturn(new VectorRebuildResult(true, "memory", 7L, null,
                        false, false, 2, 2, 0, 0, 4L, List.of()));

        mockMvc.perform(post("/api/memory/vectors/rebuild"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.indexed").value(2));
        verify(vectorBackfillService).rebuildMemory(eq(7L), eq(false), eq(false));

        ReflectionTestUtils.setField(controller, "vectorBackfillService", null);
        mockMvc.perform(post("/api/knowledge/vectors/rebuild"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").exists());
    }
}
