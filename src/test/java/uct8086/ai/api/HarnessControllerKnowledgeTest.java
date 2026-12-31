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
import uct8086.ai.rag.persistence.KnowledgeChunkEntity;
import uct8086.ai.rag.model.KnowledgeDocumentDetail;
import uct8086.ai.rag.persistence.KnowledgeDocumentEntity;
import uct8086.ai.rag.model.KnowledgeHit;
import uct8086.ai.rag.model.KnowledgeIngestCommand;
import uct8086.ai.rag.model.KnowledgeIngestResult;
import uct8086.ai.rag.knowledge.KnowledgeIngestService;
import uct8086.ai.rag.model.KnowledgeNotFoundException;
import uct8086.ai.rag.model.KnowledgeSearchOptions;
import uct8086.ai.rag.model.KnowledgeSearchResult;
import uct8086.ai.rag.knowledge.KnowledgeService;
import uct8086.ai.rag.knowledge.LegacyKnowledgeMigrator;
import uct8086.ai.rag.model.LegacyMigrationResult;
import uct8086.ai.skills.service.SkillRegistry;
import uct8086.ai.tasks.TaskManager;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP contract tests for the knowledge endpoints: legacy ingest/search fields stay
 * compatible while new document/citation fields and management endpoints are added.
 */
class HarnessControllerKnowledgeTest {

    private KnowledgeIngestService ingestService;
    private KnowledgeService knowledgeService;
    private LegacyKnowledgeMigrator legacyKnowledgeMigrator;
    private HarnessController controller;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        ingestService = mock(KnowledgeIngestService.class);
        knowledgeService = mock(KnowledgeService.class);
        legacyKnowledgeMigrator = mock(LegacyKnowledgeMigrator.class);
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
        ReflectionTestUtils.setField(controller, "knowledgeIngestService", ingestService);
        ReflectionTestUtils.setField(controller, "knowledgeService", knowledgeService);
        ReflectionTestUtils.setField(controller, "legacyKnowledgeMigrator", legacyKnowledgeMigrator);
        ReflectionTestUtils.setField(controller, "properties", new HarnessProperties());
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

    private static KnowledgeDocumentEntity document(String id) {
        KnowledgeDocumentEntity doc = new KnowledgeDocumentEntity();
        doc.setId(id);
        doc.setOwnerUserId(7L);
        doc.setTitle("Title-" + id);
        doc.setCollection("docs");
        doc.setVisibility("shared");
        doc.setStatus("active");
        doc.setChunkCount(2);
        return doc;
    }

    private static KnowledgeHit hit(String chunkId, String documentId, String content, double score) {
        return new KnowledgeHit(chunkId, documentId, "Title-" + documentId, "Section-" + documentId,
                content, null, score, "hash-" + chunkId, "docs", 0);
    }

    // ========== ingest ==========

    @Test
    void legacyIngestPayloadStillWorksAndResponseAddsDocumentFields() throws Exception {
        when(ingestService.ingest(eq(7L), any(KnowledgeIngestCommand.class)))
                .thenReturn(new KnowledgeIngestResult(true, "d1", 3, "Title",
                        false, "active", null, "docs", "shared"));

        mockMvc.perform(post("/api/knowledge/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"hello knowledge\",\"metadata\":{\"source\":\"wiki\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.documentId").value("d1"))
                .andExpect(jsonPath("$.chunks").value(3))
                .andExpect(jsonPath("$.title").value("Title"))
                .andExpect(jsonPath("$.deduplicated").value(false))
                .andExpect(jsonPath("$.status").value("active"))
                .andExpect(jsonPath("$.error").doesNotExist());

        ArgumentCaptor<KnowledgeIngestCommand> captor = ArgumentCaptor.forClass(KnowledgeIngestCommand.class);
        verify(ingestService).ingest(eq(7L), captor.capture());
        assertThat(captor.getValue().content()).isEqualTo("hello knowledge");
        assertThat(captor.getValue().metadata()).containsEntry("source", "wiki");
        assertThat(captor.getValue().title()).isNull();
        assertThat(captor.getValue().collection()).isNull();
        assertThat(captor.getValue().visibility()).isNull();
    }

    @Test
    void ingestAcceptsOptionalTitleCollectionVisibility() throws Exception {
        when(ingestService.ingest(eq(7L), any(KnowledgeIngestCommand.class)))
                .thenReturn(new KnowledgeIngestResult(true, "d2", 1, "Custom",
                        false, "active", null, "ops", "private"));

        mockMvc.perform(post("/api/knowledge/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"hello\",\"title\":\"Custom\",\"collection\":\"ops\",\"visibility\":\"private\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.visibility").value("private"))
                .andExpect(jsonPath("$.collection").value("ops"));

        ArgumentCaptor<KnowledgeIngestCommand> captor = ArgumentCaptor.forClass(KnowledgeIngestCommand.class);
        verify(ingestService).ingest(eq(7L), captor.capture());
        assertThat(captor.getValue().title()).isEqualTo("Custom");
        assertThat(captor.getValue().collection()).isEqualTo("ops");
        assertThat(captor.getValue().visibility()).isEqualTo("private");
    }

    @Test
    void ingestRejectsBlankContentWith400() throws Exception {
        mockMvc.perform(post("/api/knowledge/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("knowledge_rejected"));

        mockMvc.perform(post("/api/knowledge/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("knowledge_rejected"));
        verifyNoInteractions(ingestService);
    }

    @Test
    void ingestReturnsSuccessFalseOnVectorFailureAndUnexpectedException() throws Exception {
        when(ingestService.ingest(eq(7L), any(KnowledgeIngestCommand.class)))
                .thenReturn(new KnowledgeIngestResult(false, "d1", 2, "Title",
                        false, "failed", "vector down", "docs", "shared"));

        mockMvc.perform(post("/api/knowledge/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"hello\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.status").value("failed"))
                .andExpect(jsonPath("$.error").value("vector down"));

        when(ingestService.ingest(eq(7L), any(KnowledgeIngestCommand.class)))
                .thenThrow(new RuntimeException("db exploded"));
        mockMvc.perform(post("/api/knowledge/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"hello\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("db exploded"));
    }

    // ========== search ==========

    @Test
    void searchKeepsLegacyFieldsAddsCitationsAndClampsTopK() throws Exception {
        when(knowledgeService.search(eq(7L), eq("question"), any(KnowledgeSearchOptions.class)))
                .thenReturn(new KnowledgeSearchResult(
                        List.of(hit("c1", "d1", "content one", 0.75),
                                hit("c2", "d2", "content two", 0.5)),
                        "hybrid", 2, 2, 1, false));

        mockMvc.perform(get("/api/knowledge/search").param("q", "question").param("topK", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].content").value("content one"))
                .andExpect(jsonPath("$[0].metadata.documentId").value("d1"))
                .andExpect(jsonPath("$[0].metadata.chunkId").value("c1"))
                .andExpect(jsonPath("$[0].metadata.title").value("Title-d1"))
                .andExpect(jsonPath("$[0].metadata.citationId").value(1))
                .andExpect(jsonPath("$[0].documentId").value("d1"))
                .andExpect(jsonPath("$[0].chunkId").value("c1"))
                .andExpect(jsonPath("$[0].title").value("Title-d1"))
                .andExpect(jsonPath("$[0].sectionPath").value("Section-d1"))
                .andExpect(jsonPath("$[0].score").value(0.75))
                .andExpect(jsonPath("$[0].citationId").value(1))
                .andExpect(jsonPath("$[1].content").value("content two"))
                .andExpect(jsonPath("$[1].citationId").value(2));

        ArgumentCaptor<KnowledgeSearchOptions> captor = ArgumentCaptor.forClass(KnowledgeSearchOptions.class);
        verify(knowledgeService).search(eq(7L), eq("question"), captor.capture());
        assertThat(captor.getValue().topK()).isEqualTo(20); // max-top-k default
        assertThat(captor.getValue().collection()).isNull();
        assertThat(captor.getValue().documentId()).isNull();
    }

    @Test
    void searchPassesCollectionAndDocumentFilters() throws Exception {
        when(knowledgeService.search(eq(7L), eq("q"), any(KnowledgeSearchOptions.class)))
                .thenReturn(KnowledgeSearchResult.empty());

        mockMvc.perform(get("/api/knowledge/search")
                        .param("q", "q")
                        .param("topK", "3")
                        .param("collection", "docs")
                        .param("documentId", "d1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());

        ArgumentCaptor<KnowledgeSearchOptions> captor = ArgumentCaptor.forClass(KnowledgeSearchOptions.class);
        verify(knowledgeService).search(eq(7L), eq("q"), captor.capture());
        assertThat(captor.getValue().topK()).isEqualTo(3);
        assertThat(captor.getValue().collection()).isEqualTo("docs");
        assertThat(captor.getValue().documentId()).isEqualTo("d1");
    }

    @Test
    void searchValidatesBlankQueryAndTopKAndDegradesOnServiceException() throws Exception {
        mockMvc.perform(get("/api/knowledge/search").param("q", "   "))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("knowledge_rejected"));
        mockMvc.perform(get("/api/knowledge/search").param("q", "q").param("topK", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("knowledge_rejected"));
        verifyNoInteractions(knowledgeService);

        when(knowledgeService.search(eq(7L), eq("q"), any(KnowledgeSearchOptions.class)))
                .thenThrow(new RuntimeException("search backend down"));
        mockMvc.perform(get("/api/knowledge/search").param("q", "q"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
    }

    // ========== documents management ==========

    @Test
    void listDocumentsUsesCurrentUserAndClampsPagination() throws Exception {
        KnowledgeDocumentEntity d1 = document("d1");
        when(knowledgeService.listDocuments(7L, "docs", 0, 100)).thenReturn(List.of(d1));

        mockMvc.perform(get("/api/knowledge/documents")
                        .param("offset", "-5")
                        .param("limit", "500")
                        .param("collection", "docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value("d1"))
                .andExpect(jsonPath("$[0].title").value("Title-d1"))
                .andExpect(jsonPath("$[0].ownerUserId").value(7));

        verify(knowledgeService).listDocuments(7L, "docs", 0, 100);
    }

    @Test
    void getDocumentReturnsDetailAnd404WhenMissing() throws Exception {
        KnowledgeChunkEntity chunk = new KnowledgeChunkEntity();
        chunk.setId("c1");
        chunk.setDocumentId("d1");
        chunk.setLevel("child");
        chunk.setContent("chunk body");
        when(knowledgeService.getDocument(7L, "d1"))
                .thenReturn(new KnowledgeDocumentDetail(document("d1"), List.of(chunk)));
        when(knowledgeService.getDocument(7L, "missing")).thenReturn(null);

        mockMvc.perform(get("/api/knowledge/documents/d1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.document.id").value("d1"))
                .andExpect(jsonPath("$.chunks[0].id").value("c1"))
                .andExpect(jsonPath("$.chunks[0].content").value("chunk body"));

        mockMvc.perform(get("/api/knowledge/documents/missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
    }

    @Test
    void deleteDocumentReturnsDeletedOr404() throws Exception {
        when(knowledgeService.deleteDocument(7L, "d1")).thenReturn(true);
        when(knowledgeService.deleteDocument(7L, "missing")).thenReturn(false);

        mockMvc.perform(delete("/api/knowledge/documents/d1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true))
                .andExpect(jsonPath("$.documentId").value("d1"));

        mockMvc.perform(delete("/api/knowledge/documents/missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
    }

    @Test
    void reindexDocumentReturnsResultAnd404WhenMissing() throws Exception {
        when(knowledgeService.reindexDocument(7L, "d1")).thenReturn(
                new KnowledgeIngestResult(true, "d1", 2, "Title-d1", false, "active",
                        null, "docs", "shared"));
        when(knowledgeService.reindexDocument(7L, "missing"))
                .thenThrow(new KnowledgeNotFoundException("not found"));

        mockMvc.perform(post("/api/knowledge/documents/d1/reindex"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.documentId").value("d1"))
                .andExpect(jsonPath("$.chunks").value(2))
                .andExpect(jsonPath("$.status").value("active"));

        mockMvc.perform(post("/api/knowledge/documents/missing/reindex"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
    }

    // ========== legacy migration ==========

    @Test
    void migrateLegacyReturnsStatsContractWithDefaults() throws Exception {
        when(legacyKnowledgeMigrator.migrate(org.mockito.ArgumentMatchers.isNull(), eq(false)))
                .thenReturn(LegacyMigrationResult.success(false, 10, 8, 1, 1, 0, 9,
                        List.of(new LegacyMigrationResult.LegacyMigrationError("legacy-1", "boom"))));

        mockMvc.perform(post("/api/knowledge/migrate-legacy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.dryRun").value(false))
                .andExpect(jsonPath("$.scanned").value(10))
                .andExpect(jsonPath("$.migrated").value(8))
                .andExpect(jsonPath("$.duplicate").value(1))
                .andExpect(jsonPath("$.skippedEmpty").value(1))
                .andExpect(jsonPath("$.failed").value(0))
                .andExpect(jsonPath("$.deletedLegacy").value(9))
                .andExpect(jsonPath("$.errors[0].legacyId").value("legacy-1"))
                .andExpect(jsonPath("$.errors[0].error").value("boom"))
                .andExpect(jsonPath("$.error").doesNotExist());

        verify(legacyKnowledgeMigrator).migrate(org.mockito.ArgumentMatchers.isNull(), eq(false));
    }

    @Test
    void migrateLegacyPassesLimitAndDryRunOptions() throws Exception {
        when(legacyKnowledgeMigrator.migrate(50, true))
                .thenReturn(LegacyMigrationResult.success(true, 2, 2, 0, 0, 0, 0, List.of()));

        mockMvc.perform(post("/api/knowledge/migrate-legacy")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"limit\":50,\"dryRun\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.dryRun").value(true))
                .andExpect(jsonPath("$.migrated").value(2))
                .andExpect(jsonPath("$.errors").isEmpty());

        verify(legacyKnowledgeMigrator).migrate(50, true);
    }

    @Test
    void migrateLegacyRejectsInvalidLimitWith400() throws Exception {
        mockMvc.perform(post("/api/knowledge/migrate-legacy")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"limit\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("knowledge_rejected"));
        mockMvc.perform(post("/api/knowledge/migrate-legacy")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"limit\":-3}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("knowledge_rejected"));
        verifyNoInteractions(legacyKnowledgeMigrator);
    }

    @Test
    void migrateLegacyReturnsOkFalseWhenServiceUnavailableOrFails() throws Exception {
        when(legacyKnowledgeMigrator.migrate(org.mockito.ArgumentMatchers.isNull(), eq(false)))
                .thenReturn(LegacyMigrationResult.failure("查询旧向量表失败: pg down"));

        mockMvc.perform(post("/api/knowledge/migrate-legacy")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.error").value("查询旧向量表失败: pg down"))
                .andExpect(jsonPath("$.scanned").doesNotExist());

        when(legacyKnowledgeMigrator.migrate(org.mockito.ArgumentMatchers.isNull(), eq(false)))
                .thenThrow(new RuntimeException("migration exploded"));
        mockMvc.perform(post("/api/knowledge/migrate-legacy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.error").value("migration exploded"));

        ReflectionTestUtils.setField(controller, "legacyKnowledgeMigrator", null);
        mockMvc.perform(post("/api/knowledge/migrate-legacy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.error").isNotEmpty());
    }

    @Test
    void deleteDocumentRejects403StyleCrossUserAccessAsNotFound() throws Exception {
        when(knowledgeService.deleteDocument(7L, "other")).thenReturn(false);

        mockMvc.perform(delete("/api/knowledge/documents/other"))
                .andExpect(status().isNotFound());
        verify(knowledgeService).deleteDocument(7L, "other");
        verify(knowledgeService, never()).getDocument(7L, "other");
    }
}
