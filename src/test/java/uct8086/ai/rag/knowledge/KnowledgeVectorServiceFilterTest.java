package uct8086.ai.rag.knowledge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import uct8086.ai.vector.PgDerivedVectorStore;
import uct8086.ai.vector.VectorQueryFilter;
import uct8086.ai.vector.VectorUpsertResult;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import uct8086.ai.rag.model.KnowledgeSearchOptions;
import uct8086.ai.rag.model.KnowledgeSearchResult;
import uct8086.ai.rag.persistence.KnowledgeChunkEntity;
import uct8086.ai.rag.persistence.KnowledgeDocumentEntity;
import uct8086.ai.rag.persistence.KnowledgeRepository;
import uct8086.ai.rag.rerank.RagReranker;

/**
 * Verifies the filtered/derived-store path of KnowledgeVectorService and the
 * filter-aware call from KnowledgeService.
 */
class KnowledgeVectorServiceFilterTest {

    private PgDerivedVectorStore derivedStore;
    private KnowledgeVectorService service;

    @BeforeEach
    void setUp() {
        derivedStore = mock(PgDerivedVectorStore.class);
        when(derivedStore.isEnabled()).thenReturn(true);
        when(derivedStore.isAvailable()).thenReturn(true);
        service = new KnowledgeVectorService();
        service.setVectorStore(derivedStore);
    }

    private static KnowledgeDocumentEntity doc() {
        KnowledgeDocumentEntity doc = new KnowledgeDocumentEntity();
        doc.setId("d1");
        doc.setOwnerUserId(7L);
        doc.setVisibility("private");
        doc.setCollection("docs");
        doc.setTitle("Title");
        doc.setVersion(3);
        doc.setStatus("active");
        return doc;
    }

    private static KnowledgeChunkEntity chunk() {
        KnowledgeChunkEntity chunk = new KnowledgeChunkEntity();
        chunk.setId("c1");
        chunk.setDocumentId("d1");
        chunk.setChunkIndex(0);
        chunk.setLevel("child");
        chunk.setContent("hello");
        chunk.setContentHash("hash-c1");
        chunk.setEmbeddingModel("bge-m3");
        chunk.setEmbeddingVersion("1");
        chunk.setStatus("active");
        return chunk;
    }

    @Test
    void supportsServerSideFiltersOnlyForFilteredStore() {
        assertThat(service.supportsServerSideFilters()).isTrue();

        KnowledgeVectorService plain = new KnowledgeVectorService();
        plain.setVectorStore(mock(VectorStore.class));
        assertThat(plain.supportsServerSideFilters()).isFalse();
    }

    @Test
    void searchPushesTenantCollectionAndDocumentFiltersIntoDerivedStore() {
        Document doc = Document.builder()
                .id("c1").text("")
                .metadata(Map.of(
                        KnowledgeVectorService.METADATA_TYPE, "knowledge",
                        KnowledgeVectorService.METADATA_CHUNK_ID, "c1",
                        KnowledgeVectorService.METADATA_DOCUMENT_ID, "d1"))
                .score(0.77)
                .build();
        when(derivedStore.similaritySearch(any(SearchRequest.class), any(VectorQueryFilter.class)))
                .thenReturn(List.of(doc));

        List<KnowledgeVectorService.VectorHit> hits =
                service.searchByQuery("q", 8, 0.5, 7L, "docs", "d1");

        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).chunkId()).isEqualTo("c1");
        assertThat(hits.get(0).documentId()).isEqualTo("d1");
        assertThat(hits.get(0).score()).isEqualTo(0.77);

        ArgumentCaptor<SearchRequest> requestCaptor = ArgumentCaptor.forClass(SearchRequest.class);
        ArgumentCaptor<VectorQueryFilter> filterCaptor = ArgumentCaptor.forClass(VectorQueryFilter.class);
        verify(derivedStore).similaritySearch(requestCaptor.capture(), filterCaptor.capture());
        assertThat(requestCaptor.getValue().getTopK()).isEqualTo(8);
        assertThat(requestCaptor.getValue().getSimilarityThreshold()).isEqualTo(0.5);
        assertThat(filterCaptor.getValue()).isEqualTo(VectorQueryFilter.knowledge(7L, "docs", "d1"));
        verify(derivedStore, never()).similaritySearch(any(SearchRequest.class));
    }

    @Test
    void indexAddsDerivedMetadataAndUsesIdempotentUpsert() {
        when(derivedStore.upsert(anyList(), eq(false))).thenReturn(VectorUpsertResult.ok(1, 0));

        assertThat(service.index(doc(), List.of(chunk()))).isTrue();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(derivedStore).upsert(captor.capture(), eq(false));
        Document indexed = captor.getValue().get(0);
        assertThat(indexed.getMetadata())
                .containsEntry(KnowledgeVectorService.METADATA_CONTENT_HASH, "hash-c1")
                .containsEntry(KnowledgeVectorService.METADATA_VERSION, 3)
                .containsEntry(KnowledgeVectorService.METADATA_EMBEDDING_MODEL, "bge-m3")
                .containsEntry(KnowledgeVectorService.METADATA_EMBEDDING_VERSION, "1");
        assertThat(indexed.getMetadata().keySet())
                .allSatisfy(key -> assertThat(KnowledgeVectorService.ALLOWED_METADATA_KEYS).contains(key));
    }

    @Test
    void disabledDerivedStoreSkipsSilentlyAndKeepsKnowledgeIngestUnblocked() {
        when(derivedStore.isEnabled()).thenReturn(false);
        when(derivedStore.isAvailable()).thenReturn(false);

        assertThat(service.isAvailable()).isFalse();
        assertThat(service.index(doc(), List.of(chunk()))).isTrue();
        assertThat(service.deleteChunks(List.of("c1"))).isTrue();
        assertThat(service.searchByQuery("q", 5, 0.0)).isEmpty();
        verify(derivedStore, never()).upsert(anyList(), anyBoolean());
        verify(derivedStore, never()).delete(anyList());
        verify(derivedStore, never()).similaritySearch(any(SearchRequest.class));
    }

    @Test
    void knowledgeServiceUsesFilteredRecallWhenStoreSupportsIt() {
        KnowledgeRepository repository = mock(KnowledgeRepository.class);
        KnowledgeVectorService vectorService = mock(KnowledgeVectorService.class);
        RagReranker reranker = mock(RagReranker.class);
        KnowledgeIngestService ingestService = mock(KnowledgeIngestService.class);
        uct8086.ai.core.config.HarnessProperties properties =
                new uct8086.ai.core.config.HarnessProperties();
        KnowledgeService knowledgeService = new KnowledgeService(repository, vectorService,
                reranker, ingestService, properties);

        KnowledgeDocumentEntity document = doc();
        KnowledgeChunkEntity chunk = chunk();
        when(vectorService.isAvailable()).thenReturn(true);
        when(vectorService.supportsServerSideFilters()).thenReturn(true);
        when(vectorService.searchByQuery(eq("q"), anyInt(), eq(0.0), eq(7L), eq("docs"), eq("d1")))
                .thenReturn(List.of(new KnowledgeVectorService.VectorHit("c1", "d1", 0.9,
                        Map.of("type", "knowledge"), "hello")));
        when(repository.findVisibleChunksByIds(eq(7L), any(), eq("docs"), eq("d1")))
                .thenReturn(List.of(chunk));
        when(repository.findVisibleDocumentsByIds(eq(7L), any()))
                .thenReturn(List.of(document));

        KnowledgeSearchResult result = knowledgeService.search(7L, "q",
                new KnowledgeSearchOptions(5, "docs", "d1", null, false, false));

        assertThat(result.hits()).hasSize(1);
        assertThat(result.strategy()).isEqualTo("vector");
        verify(vectorService).searchByQuery(eq("q"), anyInt(), eq(0.0), eq(7L), eq("docs"), eq("d1"));
        verify(vectorService, never()).searchByQuery(anyString(), anyInt(), anyDouble());
    }
}
