package uct8086.ai.rag.knowledge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.observability.TraceRecorder;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.rag.model.KnowledgeDocumentDetail;
import uct8086.ai.rag.model.KnowledgeHit;
import uct8086.ai.rag.model.KnowledgeIngestResult;
import uct8086.ai.rag.model.KnowledgeSearchOptions;
import uct8086.ai.rag.model.KnowledgeSearchResult;
import uct8086.ai.rag.persistence.KnowledgeChunkEntity;
import uct8086.ai.rag.persistence.KnowledgeDocumentEntity;
import uct8086.ai.rag.persistence.KnowledgeRepository;
import uct8086.ai.rag.rerank.RagReranker;

class KnowledgeServiceTest {

    private KnowledgeRepository repository;
    private KnowledgeVectorService vectorService;
    private RagReranker reranker;
    private KnowledgeIngestService ingestService;
    private HarnessProperties properties;
    private KnowledgeService service;
    private TraceRecorder traceRecorder;

    @BeforeEach
    void setUp() {
        repository = mock(KnowledgeRepository.class);
        vectorService = mock(KnowledgeVectorService.class);
        reranker = mock(RagReranker.class);
        ingestService = mock(KnowledgeIngestService.class);
        properties = new HarnessProperties();
        service = new KnowledgeService(repository, vectorService, reranker, ingestService, properties);
        traceRecorder = mock(TraceRecorder.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "traceRecorder", traceRecorder);
    }

    private static KnowledgeDocumentEntity doc(String id) {
        KnowledgeDocumentEntity document = new KnowledgeDocumentEntity();
        document.setId(id);
        document.setTitle("Title-" + id);
        document.setCollection("docs");
        document.setVisibility("shared");
        document.setOwnerUserId(7L);
        document.setStatus("active");
        return document;
    }

    private static KnowledgeChunkEntity chunk(String id, String documentId) {
        KnowledgeChunkEntity chunk = new KnowledgeChunkEntity();
        chunk.setId(id);
        chunk.setDocumentId(documentId);
        chunk.setOwnerUserId(7L);
        chunk.setChunkIndex(0);
        chunk.setLevel("child");
        chunk.setTitle("Title-" + documentId);
        chunk.setSectionPath("Sec");
        chunk.setContent("content-" + id);
        chunk.setContentHash("hash-" + id);
        chunk.setStatus("active");
        return chunk;
    }

    private static KnowledgeChunkEntity parentChunk(String id, String documentId, String content) {
        KnowledgeChunkEntity chunk = chunk(id, documentId);
        chunk.setLevel("parent");
        chunk.setContent(content);
        return chunk;
    }

    private static KnowledgeVectorService.VectorHit vectorHit(String chunkId, String documentId, double score) {
        return new KnowledgeVectorService.VectorHit(chunkId, documentId, score,
                Map.of(KnowledgeVectorService.METADATA_TYPE, "knowledge"), "content-" + chunkId);
    }

    @Test
    void vectorAndSparseAreFusedWithRrf() {
        when(vectorService.isAvailable()).thenReturn(true);
        when(vectorService.searchByQuery(eq("q"), anyInt(), anyDouble())).thenReturn(List.of(
                vectorHit("c1", "d1", 0.9),
                vectorHit("c2", "d2", 0.8)));
        when(repository.findVisibleChunksByIds(eq(7L), anyCollection(), isNull(), isNull()))
                .thenReturn(List.of(chunk("c1", "d1"), chunk("c2", "d2")));
        when(repository.searchFulltext(eq(7L), eq("q"), isNull(), isNull(), anyInt()))
                .thenReturn(List.of(chunk("c2", "d2"), chunk("c3", "d3")));
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d1"), doc("d2"), doc("d3")));
        when(reranker.rerank(eq(7L), eq("q"), anyList())).thenReturn(Optional.empty());

        KnowledgeSearchResult result = service.search(7L, "q", KnowledgeSearchOptions.of(5));

        assertThat(result.strategy()).isEqualTo("hybrid");
        assertThat(result.vectorHits()).isEqualTo(2);
        assertThat(result.sparseHits()).isEqualTo(2);
        assertThat(result.totalCandidates()).isEqualTo(3);
        assertThat(result.reranked()).isFalse();
        assertThat(result.hits()).extracting(KnowledgeHit::chunkId).containsExactly("c2", "c1", "c3");
        // c2 = vector rank2 + sparse rank1; rrfK = 60
        assertThat(result.hits().get(0).score()).isCloseTo(1.0 / 62 + 1.0 / 61, within(1e-9));
        assertThat(result.hits().get(1).score()).isCloseTo(1.0 / 61, within(1e-9));
        assertThat(result.hits().get(2).score()).isCloseTo(1.0 / 62, within(1e-9));
        assertThat(result.hits().get(0).title()).isEqualTo("Title-d2");
        assertThat(result.hits().get(0).collection()).isEqualTo("docs");
        verify(traceRecorder).record(eq("vector_recall"), any(), eq("ok"), anyLong(), anyMap());
        verify(traceRecorder).record(eq("sparse_recall"), any(), eq("ok"), anyLong(), anyMap());
        verify(traceRecorder).record(eq("fusion"), any(), eq("ok"), anyLong(), anyMap());
        verify(traceRecorder).record(eq("rerank"), any(), eq("degraded"), anyLong(), anyMap());
    }

    @Test
    void hybridDisabledUsesVectorSimilarityAndEnforcesThreshold() {
        properties.getRag().setHybridEnabled(false);
        when(vectorService.isAvailable()).thenReturn(true);
        when(vectorService.searchByQuery(eq("q"), anyInt(), eq(0.7))).thenReturn(List.of(
                vectorHit("c1", "d1", 0.8),
                vectorHit("c2", "d2", 0.6)));
        when(repository.findVisibleChunksByIds(eq(7L), anyCollection(), isNull(), isNull()))
                .thenReturn(List.of(chunk("c1", "d1"), chunk("c2", "d2")));
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d1"), doc("d2")));

        KnowledgeSearchResult result = service.search(7L, "q",
                new KnowledgeSearchOptions(5, null, null, 0.7, false, false));

        assertThat(result.strategy()).isEqualTo("vector");
        assertThat(result.hits()).extracting(KnowledgeHit::chunkId).containsExactly("c1");
        assertThat(result.hits().get(0).score()).isEqualTo(0.8);
        verify(repository, never()).searchFulltext(any(), any(), any(), any(), anyInt());
        verify(reranker, never()).rerank(any(), any(), any());
    }

    @Test
    void unauthorizedOrOrphanVectorHitsAreDropped() {
        when(vectorService.isAvailable()).thenReturn(true);
        when(vectorService.searchByQuery(eq("q"), anyInt(), anyDouble()))
                .thenReturn(List.of(vectorHit("orphan", "d1", 0.95)));
        when(repository.findVisibleChunksByIds(eq(7L), anyCollection(), isNull(), isNull()))
                .thenReturn(List.of());
        when(repository.searchFulltext(eq(7L), eq("q"), isNull(), isNull(), anyInt()))
                .thenReturn(List.of());
        when(repository.searchByLike(eq(7L), anyList(), isNull(), isNull(), anyInt()))
                .thenReturn(List.of());

        KnowledgeSearchResult result = service.search(7L, "q", KnowledgeSearchOptions.defaults());

        assertThat(result.isEmpty()).isTrue();
        assertThat(result.strategy()).isEqualTo("none");
        verify(repository, never()).findVisibleDocumentsByIds(any(), anyCollection());
    }

    @Test
    void sparseRecallFiltersParentAndInactiveChunks() {
        when(vectorService.isAvailable()).thenReturn(false);
        KnowledgeChunkEntity parent = parentChunk("p1", "d1", "parent");
        KnowledgeChunkEntity inactive = chunk("c2", "d2");
        inactive.setStatus("deleted");
        when(repository.searchFulltext(eq(7L), eq("q"), isNull(), isNull(), anyInt()))
                .thenReturn(List.of(parent, inactive, chunk("c1", "d1")));
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d1")));

        KnowledgeSearchResult result = service.search(7L, "q",
                new KnowledgeSearchOptions(3, null, null, null, false, false));

        assertThat(result.strategy()).isEqualTo("keyword");
        assertThat(result.hits()).extracting(KnowledgeHit::chunkId).containsExactly("c1");
    }

    @Test
    void emptyFulltextFallsBackToKeywordLike() {
        when(vectorService.isAvailable()).thenReturn(false);
        when(repository.searchFulltext(eq(7L), eq("向量检索 java"), isNull(), isNull(), anyInt()))
                .thenReturn(List.of());
        when(repository.searchByLike(eq(7L), anyList(), isNull(), isNull(), anyInt()))
                .thenReturn(List.of(chunk("c1", "d1")));
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d1")));

        KnowledgeSearchResult result = service.search(7L, "向量检索 java",
                new KnowledgeSearchOptions(3, null, null, null, false, false));

        assertThat(result.strategy()).isEqualTo("keyword");
        assertThat(result.hits()).extracting(KnowledgeHit::chunkId).containsExactly("c1");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> keywordsCaptor = ArgumentCaptor.forClass(List.class);
        verify(repository).searchByLike(eq(7L), keywordsCaptor.capture(), isNull(), isNull(), anyInt());
        assertThat(keywordsCaptor.getValue()).contains("向量", "量检", "检索", "java");
    }

    @Test
    void fulltextFailureFallsBackToKeywordLike() {
        when(vectorService.isAvailable()).thenReturn(false);
        when(repository.searchFulltext(eq(7L), eq("keyword query"), isNull(), isNull(), anyInt()))
                .thenThrow(new RuntimeException("ngram parser unavailable"));
        when(repository.searchByLike(eq(7L), anyList(), isNull(), isNull(), anyInt()))
                .thenReturn(List.of(chunk("c1", "d1")));
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d1")));

        KnowledgeSearchResult result = service.search(7L, "keyword query",
                new KnowledgeSearchOptions(3, null, null, null, false, false));

        assertThat(result.hits()).extracting(KnowledgeHit::chunkId).containsExactly("c1");
        verify(repository).searchByLike(eq(7L), anyList(), isNull(), isNull(), anyInt());
    }

    @Test
    void collectionAndDocumentFiltersArePushedToVectorHydrationAndSparseSql() {
        when(vectorService.isAvailable()).thenReturn(true);
        when(vectorService.searchByQuery(eq("q"), eq(20), eq(0.0)))
                .thenReturn(List.of(vectorHit("c1", "d1", 0.9)));
        when(repository.findVisibleChunksByIds(7L, List.of("c1"), "docs", "d1"))
                .thenReturn(List.of(chunk("c1", "d1")));
        when(repository.searchFulltext(7L, "q", "docs", "d1", 20)).thenReturn(List.of());
        when(repository.searchByLike(eq(7L), anyList(), eq("docs"), eq("d1"), eq(20)))
                .thenReturn(List.of());
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d1")));

        KnowledgeSearchResult result = service.search(7L, "q",
                new KnowledgeSearchOptions(3, " docs ", " d1 ", null, false, false));

        assertThat(result.hits()).hasSize(1);
        assertThat(result.hits().get(0).chunkId()).isEqualTo("c1");
        verify(vectorService).searchByQuery("q", 20, 0.0);
        verify(repository).findVisibleChunksByIds(7L, List.of("c1"), "docs", "d1");
        verify(repository).searchFulltext(7L, "q", "docs", "d1", 20);
        verify(repository).findVisibleDocumentsByIds(eq(7L), anyCollection());
    }

    @Test
    void topKTruncatesResultsAndClampsToConfiguredMax() {
        when(vectorService.isAvailable()).thenReturn(true);
        when(vectorService.searchByQuery(eq("q"), anyInt(), anyDouble())).thenReturn(List.of(
                vectorHit("c1", "d1", 0.9), vectorHit("c2", "d2", 0.8),
                vectorHit("c3", "d3", 0.7), vectorHit("c4", "d4", 0.6)));
        when(repository.findVisibleChunksByIds(eq(7L), anyCollection(), isNull(), isNull()))
                .thenReturn(List.of(chunk("c1", "d1"), chunk("c2", "d2"),
                        chunk("c3", "d3"), chunk("c4", "d4")));
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d1"), doc("d2"), doc("d3"), doc("d4")));
        when(repository.searchFulltext(eq(7L), eq("q"), isNull(), isNull(), anyInt()))
                .thenReturn(List.of());
        when(repository.searchByLike(eq(7L), anyList(), isNull(), isNull(), anyInt()))
                .thenReturn(List.of());

        KnowledgeSearchResult result = service.search(7L, "q",
                new KnowledgeSearchOptions(2, null, null, null, false, false));

        assertThat(result.hits()).hasSize(2);
        assertThat(result.totalCandidates()).isEqualTo(4);
        assertThat(result.hits()).extracting(KnowledgeHit::chunkId).containsExactly("c1", "c2");
    }

    @Test
    void rerankReordersHitsAndKeepsRemainingCandidates() {
        when(vectorService.isAvailable()).thenReturn(true);
        when(vectorService.searchByQuery(eq("q"), anyInt(), anyDouble())).thenReturn(List.of(
                vectorHit("c1", "d1", 0.9), vectorHit("c2", "d2", 0.8)));
        when(repository.findVisibleChunksByIds(eq(7L), anyCollection(), isNull(), isNull()))
                .thenReturn(List.of(chunk("c1", "d1"), chunk("c2", "d2")));
        when(repository.searchFulltext(eq(7L), eq("q"), isNull(), isNull(), anyInt())).thenReturn(List.of());
        when(repository.searchByLike(eq(7L), anyList(), isNull(), isNull(), anyInt())).thenReturn(List.of());
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d1"), doc("d2")));
        when(reranker.rerank(eq(7L), eq("q"), anyList())).thenReturn(Optional.of(List.of("c2")));

        KnowledgeSearchResult result = service.search(7L, "q", KnowledgeSearchOptions.of(5));

        assertThat(result.reranked()).isTrue();
        assertThat(result.hits()).extracting(KnowledgeHit::chunkId).containsExactly("c2", "c1");
    }

    @Test
    void rerankValidEmptyReturnsNoHitsWithoutFallingBackToFusedOrder() {
        when(vectorService.isAvailable()).thenReturn(true);
        when(vectorService.searchByQuery(eq("q"), anyInt(), anyDouble())).thenReturn(List.of(
                vectorHit("c1", "d1", 0.9), vectorHit("c2", "d2", 0.8)));
        when(repository.findVisibleChunksByIds(eq(7L), anyCollection(), isNull(), isNull()))
                .thenReturn(List.of(chunk("c1", "d1"), chunk("c2", "d2")));
        when(repository.searchFulltext(eq(7L), eq("q"), isNull(), isNull(), anyInt())).thenReturn(List.of());
        when(repository.searchByLike(eq(7L), anyList(), isNull(), isNull(), anyInt())).thenReturn(List.of());
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d1"), doc("d2")));
        when(reranker.rerank(eq(7L), eq("q"), anyList())).thenReturn(Optional.of(List.of()));

        KnowledgeSearchResult result = service.search(7L, "q", KnowledgeSearchOptions.of(5));

        assertThat(result.isEmpty()).isTrue();
        assertThat(result.hits()).isEmpty();
        assertThat(result.strategy()).isEqualTo("none");
        assertThat(result.reranked()).isTrue();
        assertThat(result.rerankSelected()).isEmpty();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> attrsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("rerank"), eq("llm"), eq("ok"), anyLong(), attrsCaptor.capture());
        assertThat(attrsCaptor.getValue())
                .containsEntry("outcome", "no_relevant")
                .containsEntry("noRelevant", true)
                .containsEntry("degraded", false)
                .containsEntry("selectedIds", List.of())
                .containsEntry("reranked", true);
    }

    @Test
    void rerankDegradedFallsBackToFusedOrderAndRecordsDistinctOutcome() {
        when(vectorService.isAvailable()).thenReturn(true);
        when(vectorService.searchByQuery(eq("q"), anyInt(), anyDouble())).thenReturn(List.of(
                vectorHit("c1", "d1", 0.9), vectorHit("c2", "d2", 0.8)));
        when(repository.findVisibleChunksByIds(eq(7L), anyCollection(), isNull(), isNull()))
                .thenReturn(List.of(chunk("c1", "d1"), chunk("c2", "d2")));
        when(repository.searchFulltext(eq(7L), eq("q"), isNull(), isNull(), anyInt())).thenReturn(List.of());
        when(repository.searchByLike(eq(7L), anyList(), isNull(), isNull(), anyInt())).thenReturn(List.of());
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d1"), doc("d2")));
        when(reranker.rerank(eq(7L), eq("q"), anyList())).thenReturn(Optional.empty());

        KnowledgeSearchResult result = service.search(7L, "q", KnowledgeSearchOptions.of(5));

        assertThat(result.reranked()).isFalse();
        assertThat(result.hits()).extracting(KnowledgeHit::chunkId).containsExactly("c1", "c2");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> attrsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(traceRecorder).record(eq("rerank"), eq("llm"), eq("degraded"), anyLong(), attrsCaptor.capture());
        assertThat(attrsCaptor.getValue())
                .containsEntry("outcome", "rerank_degraded")
                .containsEntry("noRelevant", false)
                .containsEntry("degraded", true)
                .containsEntry("reranked", false);
    }

    @Test
    void rerankFailureDegradesToFusedOrderAndConfigDisablesRerank() {
        when(vectorService.isAvailable()).thenReturn(true);
        when(vectorService.searchByQuery(eq("q"), anyInt(), anyDouble())).thenReturn(List.of(
                vectorHit("c1", "d1", 0.9), vectorHit("c2", "d2", 0.8)));
        when(repository.findVisibleChunksByIds(eq(7L), anyCollection(), isNull(), isNull()))
                .thenReturn(List.of(chunk("c1", "d1"), chunk("c2", "d2")));
        when(repository.searchFulltext(eq(7L), eq("q"), isNull(), isNull(), anyInt())).thenReturn(List.of());
        when(repository.searchByLike(eq(7L), anyList(), isNull(), isNull(), anyInt())).thenReturn(List.of());
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection()))
                .thenReturn(List.of(doc("d1"), doc("d2")));
        when(reranker.rerank(eq(7L), eq("q"), anyList())).thenThrow(new RuntimeException("llm down"));

        KnowledgeSearchResult result = service.search(7L, "q", KnowledgeSearchOptions.of(5));

        assertThat(result.reranked()).isFalse();
        assertThat(result.hits()).extracting(KnowledgeHit::chunkId).containsExactly("c1", "c2");
        verify(traceRecorder).record(eq("rerank"), any(), eq("degraded"), anyLong(), anyMap());

        properties.getRag().setRerankEnabled(false);
        KnowledgeSearchResult disabled = service.search(7L, "q", KnowledgeSearchOptions.of(5));
        assertThat(disabled.reranked()).isFalse();
        verify(reranker, org.mockito.Mockito.times(1)).rerank(eq(7L), eq("q"), anyList());
    }

    @Test
    void parentChunkExpansionAttachesParentContentAndCanBeDisabled() {
        KnowledgeChunkEntity child = chunk("c1", "d1");
        child.setParentId("p1");
        when(vectorService.isAvailable()).thenReturn(true);
        when(vectorService.searchByQuery(eq("q"), anyInt(), anyDouble()))
                .thenReturn(List.of(vectorHit("c1", "d1", 0.9)));
        when(repository.findVisibleChunksByIds(eq(7L), anyCollection(), isNull(), isNull()))
                .thenReturn(List.of(child));
        when(repository.searchFulltext(eq(7L), eq("q"), isNull(), isNull(), anyInt())).thenReturn(List.of());
        when(repository.searchByLike(eq(7L), anyList(), isNull(), isNull(), anyInt())).thenReturn(List.of());
        when(repository.findVisibleDocumentsByIds(eq(7L), anyCollection())).thenReturn(List.of(doc("d1")));
        when(repository.findChunksByIds(List.of("p1")))
                .thenReturn(List.of(parentChunk("p1", "d1", "PARENT CONTENT")));

        KnowledgeSearchResult expanded = service.search(7L, "q", KnowledgeSearchOptions.of(5));

        assertThat(expanded.hits()).hasSize(1);
        assertThat(expanded.hits().get(0).parentContent()).isEqualTo("PARENT CONTENT");
        assertThat(expanded.hits().get(0).effectiveContent()).isEqualTo("PARENT CONTENT");
        verify(repository).findChunksByIds(List.of("p1"));

        KnowledgeSearchResult disabled = service.search(7L, "q",
                new KnowledgeSearchOptions(5, null, null, null, false, false));
        assertThat(disabled.hits().get(0).parentContent()).isNull();
        verify(repository, org.mockito.Mockito.times(1)).findChunksByIds(anyList());
    }

    @Test
    void readByChunkIdEnforcesVisibilityAndIncludesParent() {
        KnowledgeChunkEntity child = chunk("c1", "d1");
        child.setParentId("p1");
        when(repository.findVisibleChunkById(7L, "c1")).thenReturn(child);
        when(repository.findVisibleDocumentById(7L, "d1")).thenReturn(doc("d1"));
        when(repository.findChunkById("p1")).thenReturn(parentChunk("p1", "d1", "PARENT BODY"));

        KnowledgeHit hit = service.read(7L, "c1", null);

        assertThat(hit).isNotNull();
        assertThat(hit.chunkId()).isEqualTo("c1");
        assertThat(hit.documentId()).isEqualTo("d1");
        assertThat(hit.content()).isEqualTo("content-c1");
        assertThat(hit.parentContent()).isEqualTo("PARENT BODY");
        assertThat(hit.title()).isEqualTo("Title-d1");
        assertThat(hit.sectionPath()).isEqualTo("Sec");
        assertThat(hit.collection()).isEqualTo("docs");

        when(repository.findVisibleChunkById(7L, "hidden")).thenReturn(null);
        assertThat(service.read(7L, "hidden", null)).isNull();
        assertThat(service.read(7L, null, null)).isNull();
        assertThat(service.read(null, "c1", null)).isNull();
    }

    @Test
    void readByDocumentIdReturnsDocumentContentOrChildFallback() {
        KnowledgeDocumentEntity document = doc("d1");
        document.setContent("DOC BODY");
        when(repository.findVisibleDocumentById(7L, "d1")).thenReturn(document);

        KnowledgeHit hit = service.read(7L, null, "d1");

        assertThat(hit).isNotNull();
        assertThat(hit.documentId()).isEqualTo("d1");
        assertThat(hit.chunkId()).isNull();
        assertThat(hit.content()).isEqualTo("DOC BODY");

        KnowledgeDocumentEntity noContent = doc("d2");
        when(repository.findVisibleDocumentById(7L, "d2")).thenReturn(noContent);
        when(repository.findChildChunksByDocumentId("d2"))
                .thenReturn(List.of(chunk("c1", "d2"), chunk("c2", "d2")));
        KnowledgeHit fallback = service.read(7L, null, "d2");
        assertThat(fallback.content()).isEqualTo("content-c1\n\ncontent-c2");

        when(repository.findVisibleDocumentById(7L, "missing")).thenReturn(null);
        assertThat(service.read(7L, null, "missing")).isNull();
    }

    @Test
    void listAndGetDocumentApplyVisibilityRepositoryAndClampPagination() {
        KnowledgeDocumentEntity d1 = doc("d1");
        when(repository.listVisibleDocuments(7L, "docs", 0, 100)).thenReturn(List.of(d1));

        assertThat(service.listDocuments(7L, " docs ", -5, 500)).containsExactly(d1);
        verify(repository).listVisibleDocuments(7L, "docs", 0, 100);
        assertThat(service.listDocuments(null, "docs", 0, 10)).isEmpty();

        when(repository.findVisibleDocumentById(7L, "d1")).thenReturn(d1);
        when(repository.findChunksByDocumentId("d1")).thenReturn(List.of(chunk("c1", "d1")));

        KnowledgeDocumentDetail detail = service.getDocument(7L, "d1");
        assertThat(detail).isNotNull();
        assertThat(detail.document().getId()).isEqualTo("d1");
        assertThat(detail.chunks()).hasSize(1);
        assertThat(service.getDocument(7L, "missing")).isNull();
        assertThat(service.getDocument(7L, " ")).isNull();
    }

    @Test
    void deleteAndReindexDelegateToIngestService() {
        when(ingestService.deleteDocument(7L, "d1")).thenReturn(true);
        KnowledgeIngestResult reindexed = new KnowledgeIngestResult(true, "d1", 2, "t",
                false, "active", null, "docs", "shared");
        when(ingestService.reindexDocument(7L, "d1")).thenReturn(reindexed);

        assertThat(service.deleteDocument(7L, "d1")).isTrue();
        assertThat(service.reindexDocument(7L, "d1")).isEqualTo(reindexed);
    }

    @Test
    void blankQueryOrNullUserReturnsEmptyWithoutRepositoryCalls() {
        assertThat(service.search(null, "q", KnowledgeSearchOptions.defaults()).isEmpty()).isTrue();
        assertThat(service.search(7L, "  ", KnowledgeSearchOptions.defaults()).isEmpty()).isTrue();
        verifyNoInteractions(repository, vectorService, reranker);
    }

    @Test
    void extractKeywordsReturnsCjkBigramsAndLatinWordsBounded() {
        assertThat(KnowledgeService.extractKeywords("向量检索 Java")).containsExactly("向量", "量检", "检索", "java");
        assertThat(KnowledgeService.extractKeywords("  ")).isEmpty();
        assertThat(KnowledgeService.extractKeywords(null)).isEmpty();
        assertThat(KnowledgeService.extractKeywords("一二三四五六七八九十一二三四五六")).hasSizeLessThanOrEqualTo(8);
    }
}
