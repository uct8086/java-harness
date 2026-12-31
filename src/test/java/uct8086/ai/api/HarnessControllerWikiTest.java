package uct8086.ai.api;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
import uct8086.ai.rag.model.KnowledgeNotFoundException;
import uct8086.ai.rag.model.KnowledgeValidationException;
import uct8086.ai.rag.model.KnowledgeWikiDetail;
import uct8086.ai.rag.wiki.KnowledgeWikiService;
import uct8086.ai.rag.model.WikiBuildRequest;
import uct8086.ai.rag.model.WikiBuildResult;
import uct8086.ai.rag.wiki.WikiBuildService;
import uct8086.ai.rag.model.WikiSourceRef;
import uct8086.ai.skills.service.SkillRegistry;
import uct8086.ai.tasks.TaskManager;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class HarnessControllerWikiTest {

    private KnowledgeWikiService wikiService;
    private WikiBuildService wikiBuildService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        wikiService = mock(KnowledgeWikiService.class);
        wikiBuildService = mock(WikiBuildService.class);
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
        ReflectionTestUtils.setField(controller, "wikiService", wikiService);
        ReflectionTestUtils.setField(controller, "wikiBuildService", wikiBuildService);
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

    private static KnowledgeWikiDetail detail(String id, int version) {
        LocalDateTime now = LocalDateTime.now();
        return new KnowledgeWikiDetail(id, 7L, "shared", "docs", "Title-" + id, "Topic-" + id,
                "Summary-" + id, "Content-" + id, List.of(
                new WikiSourceRef(1, "c1", "d1", "hash-c1", "Doc-d1", "Sec-d1", "docs")),
                "active", version, now, now, now);
    }

    private static WikiBuildResult success(String id, int version) {
        return new WikiBuildResult(true, detail(id, version), null, "active",
                List.of("c1"), 10, 5, 0.001);
    }

    @Test
    void listWikiReturnsDetailsWithSourceRefsAndPassesFilters() throws Exception {
        when(wikiService.list(7L, "active", "docs", "主题")).thenReturn(List.of(detail("w1", 2)));

        mockMvc.perform(get("/api/knowledge/wiki")
                        .param("status", "active")
                        .param("collection", "docs")
                        .param("topic", "主题"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].wikiId").value("w1"))
                .andExpect(jsonPath("$[0].title").value("Title-w1"))
                .andExpect(jsonPath("$[0].topic").value("Topic-w1"))
                .andExpect(jsonPath("$[0].version").value(2))
                .andExpect(jsonPath("$[0].sourceRefs[0].chunkId").value("c1"))
                .andExpect(jsonPath("$[0].sourceRefs[0].documentId").value("d1"));
        verify(wikiService).list(7L, "active", "docs", "主题");
    }

    @Test
    void getWikiReturnsDetailAnd404WhenMissing() throws Exception {
        when(wikiService.get(7L, "w1")).thenReturn(detail("w1", 1));
        when(wikiService.get(7L, "missing")).thenReturn(null);

        mockMvc.perform(get("/api/knowledge/wiki/w1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.wikiId").value("w1"))
                .andExpect(jsonPath("$.sourceRefs[0].citationIndex").value(1));

        mockMvc.perform(get("/api/knowledge/wiki/missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
    }

    @Test
    void deleteWikiArchivesAndReturns404WhenNotAllowed() throws Exception {
        when(wikiService.archive(7L, "w1")).thenReturn(true);
        when(wikiService.archive(7L, "other")).thenReturn(false);

        mockMvc.perform(delete("/api/knowledge/wiki/w1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true))
                .andExpect(jsonPath("$.archived").value(true))
                .andExpect(jsonPath("$.wikiId").value("w1"));

        mockMvc.perform(delete("/api/knowledge/wiki/other"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
    }

    @Test
    void buildWikiReturnsDetailOnSuccessAnd400OnFailure() throws Exception {
        when(wikiBuildService.build(eq(7L), any(WikiBuildRequest.class), eq("api")))
                .thenReturn(success("w1", 1));

        mockMvc.perform(post("/api/knowledge/wiki/build")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topic\":\"主题\",\"title\":\"标题提示\",\"collection\":\"docs\","
                                + "\"documentIds\":[\"d1\"],\"chunkIds\":[\"c1\"],\"visibility\":\"private\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.wikiId").value("w1"))
                .andExpect(jsonPath("$.title").value("Title-w1"))
                .andExpect(jsonPath("$.sourceRefs[0].chunkId").value("c1"));

        ArgumentCaptor<WikiBuildRequest> captor = ArgumentCaptor.forClass(WikiBuildRequest.class);
        verify(wikiBuildService).build(eq(7L), captor.capture(), eq("api"));
        assertThat(captor.getValue().topic()).isEqualTo("主题");
        assertThat(captor.getValue().title()).isEqualTo("标题提示");
        assertThat(captor.getValue().collection()).isEqualTo("docs");
        assertThat(captor.getValue().documentIds()).containsExactly("d1");
        assertThat(captor.getValue().chunkIds()).containsExactly("c1");
        assertThat(captor.getValue().visibility()).isEqualTo("private");

        when(wikiBuildService.build(eq(7L), any(WikiBuildRequest.class), eq("api")))
                .thenReturn(WikiBuildResult.failure("Wiki 构建失败: LLM 输出非法"));
        mockMvc.perform(post("/api/knowledge/wiki/build")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topic\":\"主题\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("knowledge_rejected"))
                .andExpect(jsonPath("$.message").value("Wiki 构建失败: LLM 输出非法"));
    }

    @Test
    void rebuildWikiReturnsDetailAndMapsValidationAndNotFound() throws Exception {
        when(wikiBuildService.rebuild(eq(7L), eq("w1"), any()))
                .thenReturn(success("w1", 3));
        when(wikiBuildService.rebuild(eq(7L), eq("forbidden"), any()))
                .thenThrow(new KnowledgeValidationException("无权操作该 Wiki 页"));
        when(wikiBuildService.rebuild(eq(7L), eq("missing"), any()))
                .thenThrow(new KnowledgeNotFoundException("Wiki 页不存在"));

        mockMvc.perform(post("/api/knowledge/wiki/w1/rebuild")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topic\":\"新主题\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.wikiId").value("w1"))
                .andExpect(jsonPath("$.version").value(3));
        ArgumentCaptor<WikiBuildRequest> captor = ArgumentCaptor.forClass(WikiBuildRequest.class);
        verify(wikiBuildService).rebuild(eq(7L), eq("w1"), captor.capture());
        assertThat(captor.getValue().topic()).isEqualTo("新主题");

        mockMvc.perform(post("/api/knowledge/wiki/forbidden/rebuild"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("knowledge_rejected"));

        mockMvc.perform(post("/api/knowledge/wiki/missing/rebuild"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
    }
}
