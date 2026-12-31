package uct8086.ai.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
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
import uct8086.ai.common.exception.ContextCompressionException;
import uct8086.ai.core.context.ContextCompressionService;
import uct8086.ai.core.context.ContextSummaryRenderer;
import uct8086.ai.core.context.SessionSummary;
import uct8086.ai.core.context.SessionSummaryService;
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

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies the session summary API: GET latest, GET version history, POST force rebuild,
 * ownership/404 handling and explicit rebuild failure (old summary untouched).
 */
class HarnessControllerSummaryTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();
    private static final String SUMMARY_JSON = """
            {"goal":"确认年假规则","confirmedFacts":["年假12.5天"],
             "permissions":["审批权限仅限部门经理"],
             "pinnedFacts":["12.5天","部门经理"]}
            """;

    private SessionManager sessionManager;
    private SessionSummaryService summaryService;
    private ContextCompressionService compressionService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        sessionManager = mock(SessionManager.class);
        summaryService = mock(SessionSummaryService.class);
        compressionService = mock(ContextCompressionService.class);
        HarnessController controller = new HarnessController(
                mock(AgentEngine.class),
                mock(ToolRegistry.class),
                sessionManager,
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
        ReflectionTestUtils.setField(controller, "sessionSummaryService", summaryService);
        ReflectionTestUtils.setField(controller, "contextCompressionService", compressionService);
        ReflectionTestUtils.setField(controller, "objectMapper", MAPPER);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        when(sessionManager.getSession(7L, "s1")).thenReturn(Optional.of(
                new SessionManager.ConversationSession("s1", "session",
                        Instant.now(), Instant.now(), 6)));
        when(compressionService.isEnabled()).thenReturn(true);
        authenticate(7L);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticate(long userId) {
        AuthUserPrincipal principal = new AuthUserPrincipal(userId, "tester", "Tester", List.of("USER"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    private static SessionSummary summary(int version, long upTo) {
        String text = ContextSummaryRenderer.renderFromStorage(SUMMARY_JSON, null, 3000);
        return new SessionSummary(1L + version, 7L, "s1", version, upTo, text, SUMMARY_JSON,
                "[\"12.5天\",\"部门经理\"]", 42, 6, "deepseek-flash", "v1",
                25L, LocalDateTime.of(2026, 1, 2, 3, 4, 5));
    }

    @Test
    void getSummaryReturnsLatestVersionStructurePinnedFactsAndFlags() throws Exception {
        when(summaryService.findLatestSafe(7L, "s1")).thenReturn(Optional.of(summary(2, 10L)));
        when(compressionService.isCompressing(7L, "s1")).thenReturn(true);

        mockMvc.perform(get("/api/sessions/s1/summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionId").value("s1"))
                .andExpect(jsonPath("$.exists").value(true))
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.upToMessageId").value(10))
                .andExpect(jsonPath("$.text").value(org.hamcrest.Matchers.containsString("12.5天")))
                .andExpect(jsonPath("$.structure.goal").value("确认年假规则"))
                .andExpect(jsonPath("$.structure.permissions[0]").value("审批权限仅限部门经理"))
                .andExpect(jsonPath("$.pinnedFacts[0]").value("12.5天"))
                .andExpect(jsonPath("$.pinnedFacts[1]").value("部门经理"))
                .andExpect(jsonPath("$.tokenCount").value(42))
                .andExpect(jsonPath("$.sourceMessageCount").value(6))
                .andExpect(jsonPath("$.model").value("deepseek-flash"))
                .andExpect(jsonPath("$.promptVersion").value("v1"))
                .andExpect(jsonPath("$.durationMs").value(25))
                .andExpect(jsonPath("$.createdAt").value("2026-01-02T03:04:05"))
                .andExpect(jsonPath("$.compressing").value(true))
                .andExpect(jsonPath("$.rebuildable").value(true));
        verify(summaryService).findLatestSafe(7L, "s1");
    }

    @Test
    void getSummaryForKnownSessionWithoutSummaryReturnsExistsFalse() throws Exception {
        when(summaryService.findLatestSafe(7L, "s1")).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/sessions/s1/summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionId").value("s1"))
                .andExpect(jsonPath("$.exists").value(false))
                .andExpect(jsonPath("$.version").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.pinnedFacts").isArray())
                .andExpect(jsonPath("$.pinnedFacts").isEmpty())
                .andExpect(jsonPath("$.structure").isMap())
                .andExpect(jsonPath("$.rebuildable").value(true));
    }

    @Test
    void getSummaryUnknownOrOtherUserSessionReturns404() throws Exception {
        when(sessionManager.getSession(7L, "missing")).thenReturn(Optional.empty());
        mockMvc.perform(get("/api/sessions/missing/summary"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
        verify(summaryService, never()).findLatestSafe(7L, "missing");

        authenticate(8L);
        when(sessionManager.getSession(8L, "s1")).thenReturn(Optional.empty());
        mockMvc.perform(get("/api/sessions/s1/summary"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
    }

    @Test
    void listSummariesReturnsVersionsNewestFirst() throws Exception {
        when(summaryService.listVersionsSafe(7L, "s1", 100))
                .thenReturn(List.of(summary(2, 10L), summary(1, 4L)));

        mockMvc.perform(get("/api/sessions/s1/summaries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].version").value(2))
                .andExpect(jsonPath("$[1].version").value(1));

        when(sessionManager.getSession(7L, "none")).thenReturn(Optional.empty());
        mockMvc.perform(get("/api/sessions/none/summaries"))
                .andExpect(status().isNotFound());
    }

    @Test
    void rebuildReturnsNewVersionAndPassesKeepRecentOverride() throws Exception {
        when(compressionService.rebuild(7L, "s1", 3)).thenReturn(summary(3, 12L));

        mockMvc.perform(post("/api/sessions/s1/summary/rebuild")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"keepRecent\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.exists").value(true))
                .andExpect(jsonPath("$.version").value(3))
                .andExpect(jsonPath("$.upToMessageId").value(12));
        verify(compressionService).rebuild(7L, "s1", 3);
    }

    @Test
    void rebuildWithoutBodyUsesDefaultAndFailureReturnsExplicitError() throws Exception {
        when(compressionService.rebuild(7L, "s1", null))
                .thenThrow(new ContextCompressionException("重建摘要失败: invalid_json"));

        mockMvc.perform(post("/api/sessions/s1/summary/rebuild"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("context_compression_failed"))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("invalid_json")));
        verify(compressionService).rebuild(7L, "s1", null);
    }

    @Test
    void rebuildUnknownSessionReturns404BeforeCallingService() throws Exception {
        when(sessionManager.getSession(7L, "missing")).thenReturn(Optional.empty());

        mockMvc.perform(post("/api/sessions/missing/summary/rebuild"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
        verify(compressionService, never()).rebuild(any(), any(), any());
    }
}
