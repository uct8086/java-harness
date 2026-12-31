package uct8086.ai.api;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import uct8086.ai.observability.TraceEventEntity;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.skills.service.SkillRegistry;
import uct8086.ai.tasks.TaskManager;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class HarnessControllerTraceTest {

    private TraceRecorder traceRecorder;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        traceRecorder = mock(TraceRecorder.class);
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
        ReflectionTestUtils.setField(controller, "traceRecorder", traceRecorder);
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

    private static TraceEventEntity event(long id, String traceId, Long userId, String sessionId,
                                          String stage) {
        TraceEventEntity e = new TraceEventEntity();
        e.setId(id);
        e.setTraceId(traceId);
        e.setSpanId("span-" + id);
        e.setParentSpanId("root");
        e.setUserId(userId);
        e.setSessionId(sessionId);
        e.setStage(stage);
        e.setName(stage);
        e.setStatus("ok");
        e.setDurationMs(5L);
        e.setAttributesJson("{\"route\":\"classic\"}");
        e.setCreatedAt(LocalDateTime.now());
        return e;
    }

    @Test
    void getTraceReturnsOwnedEvents() throws Exception {
        when(traceRecorder.findByTraceId("trace-1")).thenReturn(List.of(
                event(1L, "trace-1", 7L, "s1", "request.start"),
                event(2L, "trace-1", 7L, "s1", "rag_retrieve")));

        mockMvc.perform(get("/api/traces/trace-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].stage").value("request.start"))
                .andExpect(jsonPath("$[0].traceId").value("trace-1"))
                .andExpect(jsonPath("$[0].userId").value(7))
                .andExpect(jsonPath("$[0].attributesJson").value("{\"route\":\"classic\"}"))
                .andExpect(jsonPath("$[1].stage").value("rag_retrieve"));
        verify(traceRecorder).findByTraceId("trace-1");
    }

    @Test
    void getTraceRejectsOtherUserTraceAndMissingTrace() throws Exception {
        when(traceRecorder.findByTraceId("other")).thenReturn(List.of(
                event(1L, "other", 8L, "s1", "request.start")));
        when(traceRecorder.findByTraceId("missing")).thenReturn(List.of());
        when(traceRecorder.findByTraceId("legacy")).thenReturn(List.of(
                event(1L, "legacy", null, "s1", "knowledge_ingest")));

        mockMvc.perform(get("/api/traces/other"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));

        mockMvc.perform(get("/api/traces/missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));

        mockMvc.perform(get("/api/traces/legacy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].stage").value("knowledge_ingest"));
    }

    @Test
    void listTraceEventsFiltersOtherUsersAndClampsLimit() throws Exception {
        when(traceRecorder.findBySessionId("s1", 500)).thenReturn(List.of(
                event(3L, "t3", 7L, "s1", "request.complete"),
                event(2L, "t2", 8L, "s1", "request.complete"),
                event(1L, "t1", null, "s1", "knowledge_ingest")));

        mockMvc.perform(get("/api/traces").param("sessionId", "s1").param("limit", "9999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].traceId").value("t3"))
                .andExpect(jsonPath("$[1].traceId").value("t1"));
        verify(traceRecorder).findBySessionId("s1", 500);
    }

    @Test
    void listTraceEventsRejectsBlankSessionId() throws Exception {
        mockMvc.perform(get("/api/traces").param("sessionId", "   "))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("knowledge_rejected"));
    }
}
