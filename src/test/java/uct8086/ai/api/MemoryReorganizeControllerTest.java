package uct8086.ai.api;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import uct8086.ai.memory.service.MemoryProfileService;
import uct8086.ai.memory.service.MemoryService;
import uct8086.ai.memory.persistence.MemoryStore;
import uct8086.ai.memory.model.MemoryValidationException;
import uct8086.ai.skills.service.SkillRegistry;
import uct8086.ai.tasks.TaskManager;

import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MemoryReorganizeControllerTest {

    private MemoryMaintenanceService maintenanceService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        maintenanceService = mock(MemoryMaintenanceService.class);
        HarnessController controller = new HarnessController(
                mock(AgentEngine.class),
                mock(ToolRegistry.class),
                mock(SessionManager.class),
                mock(CostTracker.class),
                mock(PermissionChecker.class),
                mock(SkillRegistry.class),
                mock(MemoryStore.class),
                mock(MemoryService.class),
                mock(MemoryConsolidationService.class),
                maintenanceService,
                mock(TaskManager.class),
                mock(McpClientService.class),
                mock(McpConfigManager.class),
                mock(McpConnectionManager.class));
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private void authenticate() {
        AuthUserPrincipal principal = new AuthUserPrincipal(7L, "tester", "Tester", List.of("USER"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void reorganizeReturnsPerPhaseStatsForCurrentUser() throws Exception {
        authenticate();
        when(maintenanceService.maintainUserDetailed(7L, false, null)).thenReturn(
                new MemoryMaintenanceService.MaintenanceStats(1, 2, 1, 3, 10, 4));

        mockMvc.perform(post("/api/memory/reorganize"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exactMerged").value(1))
                .andExpect(jsonPath("$.semanticMerged").value(2))
                .andExpect(jsonPath("$.profileSummaryUpdated").value(1))
                .andExpect(jsonPath("$.profileFactsMerged").value(3))
                .andExpect(jsonPath("$.activeBefore").value(10))
                .andExpect(jsonPath("$.activeAfter").value(4))
                .andExpect(jsonPath("$.mergedTotal").value(6));
        verify(maintenanceService).maintainUserDetailed(7L, false, null);
    }

    @Test
    void reorganizeMapsIllegalArgumentAndMemoryValidationToBadRequest() throws Exception {
        authenticate();
        doThrow(new IllegalArgumentException("bad state"))
                .when(maintenanceService).maintainUserDetailed(7L, false, null);
        mockMvc.perform(post("/api/memory/reorganize"))
                .andExpect(status().isBadRequest());

        doThrow(new MemoryValidationException("bad memory"))
                .when(maintenanceService).maintainUserDetailed(7L, false, null);
        mockMvc.perform(post("/api/memory/reorganize"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void reorganizeRequiresAuthenticationAndDoesNotCallService() throws Exception {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> mockMvc.perform(post("/api/memory/reorganize")))
                .isInstanceOf(jakarta.servlet.ServletException.class)
                .hasCauseInstanceOf(IllegalStateException.class);
        verify(maintenanceService, never()).maintainUserDetailed(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyBoolean(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void reorganizeHandlesNullStatsSafely() throws Exception {
        authenticate();
        when(maintenanceService.maintainUserDetailed(7L, false, null)).thenReturn(null);

        mockMvc.perform(post("/api/memory/reorganize"))
                .andExpect(status().isOk());
    }

    @Test
    void reorganizeSupportsDryRunAndLimitParamsAndReportsMergePairs() throws Exception {
        authenticate();
        MemoryMaintenanceService.MaintenanceStats stats =
                new MemoryMaintenanceService.MaintenanceStats(1, 2, 1, 3, 10, 4, 0,
                        true, 5, 2, true, 3,
                        List.of(new MemoryMaintenanceService.MergePair(
                                "k1", "d1", "MERGE", "语义合并")),
                        new MemoryProfileService.ProfileSynthesisPreview(
                                "用户档案：性别：男", 5, List.of("f1"), "预览"));
        when(maintenanceService.maintainUserDetailed(7L, true, 5)).thenReturn(stats);

        mockMvc.perform(post("/api/memory/reorganize")
                        .param("dryRun", "true")
                        .param("maxMerges", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dryRun").value(true))
                .andExpect(jsonPath("$.maxMerges").value(5))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andExpect(jsonPath("$.remainingMergeable").value(2))
                .andExpect(jsonPath("$.merges[0].keeperId").value("k1"))
                .andExpect(jsonPath("$.merges[0].duplicateId").value("d1"))
                .andExpect(jsonPath("$.merges[0].action").value("MERGE"))
                .andExpect(jsonPath("$.profilePreview.content").value("用户档案：性别：男"));

        // "limit" is accepted as an alias for maxMerges.
        when(maintenanceService.maintainUserDetailed(7L, false, 3)).thenReturn(stats);
        mockMvc.perform(post("/api/memory/reorganize").param("limit", "3"))
                .andExpect(status().isOk());
        verify(maintenanceService).maintainUserDetailed(7L, false, 3);
    }

    @Test
    void reorganizeMapsInvalidLimitToBadRequest() throws Exception {
        authenticate();
        doThrow(new IllegalArgumentException("maxMerges 必须为正整数"))
                .when(maintenanceService).maintainUserDetailed(7L, false, 0);

        mockMvc.perform(post("/api/memory/reorganize").param("maxMerges", "0"))
                .andExpect(status().isBadRequest());
    }
}
