package uct8086.ai.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.util.List;
import java.util.Map;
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
import uct8086.ai.common.approval.ApprovalRequest;
import uct8086.ai.common.approval.ApprovalStatus;
import uct8086.ai.core.approval.PendingApproval;
import uct8086.ai.core.approval.ToolApprovalService;
import uct8086.ai.core.config.HarnessProperties;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP contract tests for {@code POST /api/chat/approvals/{approvalId}}.
 */
class HarnessControllerApprovalTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();

    private ToolApprovalService approvalService;
    private HarnessController controller;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        approvalService = new ToolApprovalService(new HarnessProperties());
        controller = newController(approvalService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        setUser(7L);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static HarnessController newController(ToolApprovalService service) {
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
                mock(MemoryMaintenanceService.class),
                mock(TaskManager.class),
                mock(McpClientService.class),
                mock(McpConfigManager.class),
                mock(McpConnectionManager.class));
        if (service != null) {
            ReflectionTestUtils.setField(controller, "toolApprovalService", service);
        }
        return controller;
    }

    private static void setUser(Long userId) {
        AuthUserPrincipal principal = new AuthUserPrincipal(userId, "user" + userId,
                "User " + userId, List.of("USER"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    private PendingApproval createPending(long userId) {
        PendingApproval pending = approvalService.create(new ApprovalRequest(
                userId, "s1", "run-1", "bash", "SHELL",
                Map.of("command", "echo hi"), "requires approval"));
        assertThat(pending).isNotNull();
        return pending;
    }

    @Test
    void approveReturns200AndResolvesApproval() throws Exception {
        PendingApproval pending = createPending(7L);

        mockMvc.perform(post("/api/chat/approvals/" + pending.approvalId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"approve\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.approvalId").value(pending.approvalId()))
                .andExpect(jsonPath("$.decision").value("approve"))
                .andExpect(jsonPath("$.status").value("APPROVED"));

        assertThat(pending.status()).isEqualTo(ApprovalStatus.APPROVED);
    }

    @Test
    void denyReturns200AndResolvesAsDenied() throws Exception {
        PendingApproval pending = createPending(7L);

        mockMvc.perform(post("/api/chat/approvals/" + pending.approvalId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"deny\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("deny"))
                .andExpect(jsonPath("$.status").value("DENIED"));

        assertThat(pending.status()).isEqualTo(ApprovalStatus.DENIED);
    }

    @Test
    void duplicateDecisionReturns409Conflict() throws Exception {
        PendingApproval pending = createPending(7L);
        mockMvc.perform(post("/api/chat/approvals/" + pending.approvalId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"approve\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/chat/approvals/" + pending.approvalId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"deny\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("conflict"))
                .andExpect(jsonPath("$.status").value("APPROVED"));
    }

    @Test
    void unknownApprovalReturns404() throws Exception {
        mockMvc.perform(post("/api/chat/approvals/no-such-approval")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"approve\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
    }

    @Test
    void crossUserDecisionReturns403AndDoesNotResolveApproval() throws Exception {
        PendingApproval pending = createPending(7L);
        setUser(8L);

        mockMvc.perform(post("/api/chat/approvals/" + pending.approvalId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"approve\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("forbidden"));

        assertThat(pending.status()).isEqualTo(ApprovalStatus.PENDING);
    }

    @Test
    void invalidOrMissingDecisionReturns400() throws Exception {
        PendingApproval pending = createPending(7L);
        for (String body : List.of("{\"decision\":\"maybe\"}", "{}")) {
            mockMvc.perform(post("/api/chat/approvals/" + pending.approvalId())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("bad_request"));
        }
        assertThat(pending.status()).isEqualTo(ApprovalStatus.PENDING);
    }

    @Test
    void unavailableApprovalServiceReturns503() throws Exception {
        HarnessController withoutService = newController(null);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(withoutService)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        mvc.perform(post("/api/chat/approvals/any-id")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"approve\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("service_unavailable"));
    }
}
