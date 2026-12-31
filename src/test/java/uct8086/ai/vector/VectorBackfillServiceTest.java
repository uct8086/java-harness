package uct8086.ai.vector;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.memory.persistence.MemoryEntity;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.persistence.MemoryMapper;
import uct8086.ai.memory.service.MemoryVectorService;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.rag.persistence.KnowledgeChunkEntity;
import uct8086.ai.rag.persistence.KnowledgeDocumentEntity;
import uct8086.ai.rag.persistence.KnowledgeRepository;
import uct8086.ai.rag.knowledge.KnowledgeVectorService;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class VectorBackfillServiceTest {

    private KnowledgeRepository repository;
    private MemoryMapper memoryMapper;
    private KnowledgeVectorService knowledgeVectorService;
    private MemoryVectorService memoryVectorService;
    private HarnessProperties properties;
    private VectorIndexMetrics metrics;
    private TraceRecorder traceRecorder;
    private VectorBackfillService service;

    @BeforeEach
    void setUp() {
        repository = mock(KnowledgeRepository.class);
        memoryMapper = mock(MemoryMapper.class);
        knowledgeVectorService = mock(KnowledgeVectorService.class);
        memoryVectorService = mock(MemoryVectorService.class);
        properties = new HarnessProperties();
        properties.getVector().setRetryCount(1);
        properties.getVector().setRetryBackoffMs(0L);
        metrics = mock(VectorIndexMetrics.class);
        traceRecorder = mock(TraceRecorder.class);
        service = new VectorBackfillService(repository, memoryMapper,
                knowledgeVectorService, memoryVectorService, properties);
        ReflectionTestUtils.setField(service, "metrics", metrics);
        ReflectionTestUtils.setField(service, "traceRecorder", traceRecorder);
    }

    private static KnowledgeDocumentEntity doc(String id) {
        KnowledgeDocumentEntity doc = new KnowledgeDocumentEntity();
        doc.setId(id);
        doc.setOwnerUserId(7L);
        doc.setTitle("Title-" + id);
        doc.setCollection("docs");
        doc.setStatus("active");
        return doc;
    }

    private static KnowledgeChunkEntity child(String id, String documentId) {
        KnowledgeChunkEntity chunk = new KnowledgeChunkEntity();
        chunk.setId(id);
        chunk.setDocumentId(documentId);
        chunk.setLevel("child");
        chunk.setContent("content-" + id);
        chunk.setContentHash("hash-" + id);
        chunk.setStatus("active");
        return chunk;
    }

    private static MemoryEntity entity(String id, long userId, String content) {
        MemoryEntity entity = new MemoryEntity();
        entity.setId(id);
        entity.setUserId(userId);
        entity.setCategory("preference");
        entity.setContent(content);
        entity.setKind("fact");
        entity.setStatus("active");
        entity.setScopeType("user");
        entity.setScopeId(String.valueOf(userId));
        entity.setSourceType("user_stated");
        entity.setImportance(3);
        entity.setVerified(false);
        entity.setContentHash("hash-" + id);
        entity.setCreatedAt(LocalDateTime.now());
        entity.setUpdatedAt(LocalDateTime.now());
        return entity;
    }

    @Test
    void rebuildKnowledgeIndexesActiveChildChunksAndReportsStats() {
        KnowledgeDocumentEntity d1 = doc("d1");
        KnowledgeChunkEntity c1 = child("c1", "d1");
        KnowledgeChunkEntity c2 = child("c2", "d1");
        KnowledgeChunkEntity parent = child("p1", "d1");
        parent.setLevel("parent");
        KnowledgeChunkEntity deleted = child("c3", "d1");
        deleted.setStatus("deleted");
        when(repository.findDocumentsForRebuild(7L, "docs")).thenReturn(List.of(d1));
        when(repository.findChildChunksByDocumentId("d1")).thenReturn(List.of(c1, parent, deleted, c2));
        when(knowledgeVectorService.isAvailable()).thenReturn(true);
        when(knowledgeVectorService.indexWithResult(eq(d1), anyList(), eq(false)))
                .thenReturn(VectorUpsertResult.ok(1, 1));

        VectorRebuildResult result = service.rebuildKnowledge(7L, "docs", false, false);

        assertThat(result.success()).isTrue();
        assertThat(result.sourceType()).isEqualTo("knowledge_chunk");
        assertThat(result.scanned()).isEqualTo(2);
        assertThat(result.indexed()).isEqualTo(1);
        assertThat(result.skipped()).isEqualTo(1);
        assertThat(result.failed()).isZero();
        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<KnowledgeChunkEntity>> captor =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(knowledgeVectorService).indexWithResult(eq(d1), captor.capture(), eq(false));
        assertThat(captor.getValue()).extracting(KnowledgeChunkEntity::getId)
                .containsExactly("c1", "c2");
        verify(metrics).recordRebuild(eq("knowledge_chunk"), eq("ok"), eq(2), any(Long.class));
        verify(traceRecorder).record(eq("vector_rebuild"), eq("knowledge_chunk"), eq("ok"),
                any(Long.class), any());
        assertThat(result.toMap()).containsEntry("indexed", 1).containsEntry("skipped", 1);
    }

    @Test
    void rebuildKnowledgeDryRunDoesNotWriteAndForceIsForwarded() {
        KnowledgeDocumentEntity d1 = doc("d1");
        when(repository.findDocumentsForRebuild(7L, null)).thenReturn(List.of(d1));
        when(repository.findChildChunksByDocumentId("d1")).thenReturn(List.of(child("c1", "d1")));
        when(knowledgeVectorService.isAvailable()).thenReturn(false);

        VectorRebuildResult dry = service.rebuildKnowledge(7L, null, true, false);
        assertThat(dry.success()).isTrue();
        assertThat(dry.dryRun()).isTrue();
        assertThat(dry.scanned()).isEqualTo(1);
        assertThat(dry.indexed()).isZero();
        verifyNoInteractions(knowledgeVectorService);

        when(knowledgeVectorService.isAvailable()).thenReturn(true);
        when(knowledgeVectorService.indexWithResult(eq(d1), anyList(), eq(true)))
                .thenReturn(VectorUpsertResult.ok(1, 0));
        VectorRebuildResult forced = service.rebuildKnowledge(7L, null, false, true);
        assertThat(forced.success()).isTrue();
        verify(knowledgeVectorService).indexWithResult(eq(d1), anyList(), eq(true));
    }

    @Test
    void rebuildKnowledgeFailsOpenWhenStoreDisabledOrUnavailable() {
        when(knowledgeVectorService.isAvailable()).thenReturn(false);

        VectorRebuildResult result = service.rebuildKnowledge(7L, "docs", false, false);

        assertThat(result.success()).isFalse();
        assertThat(result.errors()).anySatisfy(e -> assertThat(e).contains("unavailable"));
        assertThat(result.toMap()).containsEntry("success", false);
        verifyNoInteractions(repository);
        verify(metrics).recordRebuild(eq("knowledge_chunk"), eq("degraded"), eq(1), any(Long.class));
    }

    @Test
    void rebuildKnowledgeIsolatesPerDocumentFailuresRetriesAndContinues() {
        KnowledgeDocumentEntity d1 = doc("d1");
        KnowledgeDocumentEntity d2 = doc("d2");
        when(repository.findDocumentsForRebuild(7L, null)).thenReturn(List.of(d1, d2));
        when(repository.findChildChunksByDocumentId("d1")).thenReturn(List.of(child("c1", "d1")));
        when(repository.findChildChunksByDocumentId("d2")).thenReturn(List.of(child("c2", "d2")));
        when(knowledgeVectorService.isAvailable()).thenReturn(true);
        when(knowledgeVectorService.indexWithResult(eq(d1), anyList(), anyBoolean()))
                .thenReturn(VectorUpsertResult.failure(1, "transient"))
                .thenReturn(VectorUpsertResult.ok(1, 0));
        when(knowledgeVectorService.indexWithResult(eq(d2), anyList(), anyBoolean()))
                .thenThrow(new RuntimeException("db down"))
                .thenThrow(new RuntimeException("db down"));

        VectorRebuildResult result = service.rebuildKnowledge(7L, null, false, false);

        // d1 succeeds on retry; d2 fails both attempts and is isolated.
        verify(knowledgeVectorService, times(2)).indexWithResult(eq(d1), anyList(), anyBoolean());
        verify(knowledgeVectorService, times(2)).indexWithResult(eq(d2), anyList(), anyBoolean());
        assertThat(result.success()).isFalse();
        assertThat(result.scanned()).isEqualTo(2);
        assertThat(result.indexed()).isEqualTo(1);
        assertThat(result.failed()).isEqualTo(1);
        assertThat(result.errors()).anySatisfy(e -> assertThat(e).contains("db down"));
        verify(metrics).recordRebuild(eq("knowledge_chunk"), eq("degraded"), eq(2), any(Long.class));
    }

    @Test
    void rebuildMemoryIndexesUserScopedActiveEntriesAndSupportsDryRunAndForce() {
        MemoryEntity m1 = entity("m1", 7L, "prefers java");
        MemoryEntity m2 = entity("m2", 7L, "likes tea");
        MemoryEntity otherScope = entity("m3", 7L, "other scope");
        otherScope.setScopeId("8");
        MemoryEntity forgotten = entity("m4", 7L, "forgotten");
        forgotten.setStatus("forgotten");
        when(memoryMapper.findActiveByUserIdOrderByPriority(7L))
                .thenReturn(List.of(m1, m2, otherScope, forgotten));
        when(memoryVectorService.isAvailable()).thenReturn(true);
        when(memoryVectorService.indexWithResult(eq(7L), any(MemoryEntry.class), eq(false)))
                .thenReturn(VectorUpsertResult.ok(1, 0));
        when(memoryVectorService.indexWithResult(eq(7L), any(MemoryEntry.class), eq(true)))
                .thenReturn(VectorUpsertResult.ok(1, 0));

        VectorRebuildResult result = service.rebuildMemory(7L, false, false);
        assertThat(result.success()).isTrue();
        assertThat(result.sourceType()).isEqualTo("memory");
        assertThat(result.scanned()).isEqualTo(2);
        assertThat(result.indexed()).isEqualTo(2);
        verify(memoryVectorService, times(2))
                .indexWithResult(eq(7L), any(MemoryEntry.class), eq(false));

        VectorRebuildResult dry = service.rebuildMemory(7L, true, false);
        assertThat(dry.success()).isTrue();
        assertThat(dry.scanned()).isEqualTo(2);
        assertThat(dry.indexed()).isZero();
        verify(memoryVectorService, times(2))
                .indexWithResult(eq(7L), any(MemoryEntry.class), anyBoolean());

        VectorRebuildResult forced = service.rebuildMemory(7L, false, true);
        assertThat(forced.success()).isTrue();
        verify(memoryVectorService, times(2))
                .indexWithResult(eq(7L), any(MemoryEntry.class), eq(true));
    }

    @Test
    void rebuildMemoryDegradesWhenStoreUnavailableOrMapperThrows() {
        when(memoryVectorService.isAvailable()).thenReturn(false);
        VectorRebuildResult unavailable = service.rebuildMemory(7L, false, false);
        assertThat(unavailable.success()).isFalse();
        assertThat(unavailable.errors()).anySatisfy(e -> assertThat(e).contains("unavailable"));

        when(memoryMapper.findActiveByUserIdOrderByPriority(7L))
                .thenThrow(new RuntimeException("mysql down"));
        VectorRebuildResult scanFailed = service.rebuildMemory(7L, true, false);
        assertThat(scanFailed.success()).isFalse();
        assertThat(scanFailed.errors()).anySatisfy(e -> assertThat(e).contains("scan failed"));

        assertThat(service.rebuildMemory(null, false, false).success()).isFalse();
        verify(memoryVectorService, never()).indexWithResult(any(), any(), anyBoolean());
    }
}
