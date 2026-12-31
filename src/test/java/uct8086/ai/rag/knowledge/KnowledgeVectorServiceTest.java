package uct8086.ai.rag.knowledge;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import uct8086.ai.rag.persistence.KnowledgeChunkEntity;
import uct8086.ai.rag.persistence.KnowledgeDocumentEntity;

class KnowledgeVectorServiceTest {

    private VectorStore vectorStore;
    private KnowledgeVectorService service;

    @BeforeEach
    void setUp() {
        vectorStore = mock(VectorStore.class);
        service = new KnowledgeVectorService();
        service.setVectorStore(vectorStore);
    }

    private KnowledgeDocumentEntity document() {
        KnowledgeDocumentEntity doc = new KnowledgeDocumentEntity();
        doc.setId("d1");
        doc.setOwnerUserId(7L);
        doc.setVisibility("private");
        doc.setCollection("docs");
        doc.setTitle("Document title");
        doc.setStatus("active");
        return doc;
    }

    private KnowledgeChunkEntity chunk(String id, String content) {
        KnowledgeChunkEntity chunk = new KnowledgeChunkEntity();
        chunk.setId(id);
        chunk.setDocumentId("d1");
        chunk.setChunkIndex(2);
        chunk.setLevel("child");
        chunk.setTitle("Chunk title");
        chunk.setContent(content);
        chunk.setStatus("active");
        return chunk;
    }

    @Test
    void indexWritesWhitelistedMetadataWithChunkUuidAsDocumentId() {
        boolean ok = service.index(document(), List.of(chunk("c1", "hello knowledge")));

        assertThat(ok).isTrue();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(captor.capture());
        Document doc = captor.getValue().get(0);
        assertThat(doc.getId()).isEqualTo("c1");
        assertThat(doc.getText()).isEqualTo("hello knowledge");
        assertThat(doc.getMetadata())
                .containsEntry(KnowledgeVectorService.METADATA_TYPE, "knowledge")
                .containsEntry(KnowledgeVectorService.METADATA_DOCUMENT_ID, "d1")
                .containsEntry(KnowledgeVectorService.METADATA_CHUNK_ID, "c1")
                .containsEntry(KnowledgeVectorService.METADATA_OWNER_USER_ID, "7")
                .containsEntry(KnowledgeVectorService.METADATA_VISIBILITY, "private")
                .containsEntry(KnowledgeVectorService.METADATA_COLLECTION, "docs")
                .containsEntry(KnowledgeVectorService.METADATA_STATUS, "active")
                .containsEntry(KnowledgeVectorService.METADATA_CHUNK_INDEX, 2)
                .containsEntry(KnowledgeVectorService.METADATA_TITLE, "Chunk title");
        assertThat(doc.getMetadata().keySet())
                .allSatisfy(key -> assertThat(KnowledgeVectorService.ALLOWED_METADATA_KEYS).contains(key));
    }

    @Test
    void indexReturnsFalseWhenStoreUnavailableOrThrows() {
        KnowledgeVectorService noStore = new KnowledgeVectorService();
        assertThat(noStore.isAvailable()).isFalse();
        assertThat(noStore.index(document(), List.of(chunk("c1", "x")))).isFalse();

        doThrow(new RuntimeException("pgvector down")).when(vectorStore).add(anyList());
        assertThat(service.index(document(), List.of(chunk("c1", "x")))).isFalse();

        // Nothing to index is a no-op success.
        assertThat(service.index(document(), List.of())).isTrue();
        assertThat(service.index(document(), null)).isTrue();
    }

    @Test
    void deleteChunksDelegatesAndDegradesGracefully() {
        assertThat(service.deleteChunks(List.of("c1", "c2"))).isTrue();
        verify(vectorStore).delete(List.of("c1", "c2"));

        doThrow(new RuntimeException("pgvector down")).when(vectorStore).delete(anyList());
        assertThat(service.deleteChunks(List.of("c3"))).isFalse();

        KnowledgeVectorService noStore = new KnowledgeVectorService();
        assertThat(noStore.deleteChunks(List.of("c1"))).isFalse();
        assertThat(service.deleteChunks(List.of())).isTrue();
    }

    @Test
    void searchByQueryBuildsRequestFiltersNonKnowledgeDocsAndParsesScores() {
        Document knowledge = Document.builder()
                .id("c1").text("chunk one")
                .metadata(Map.of(
                        KnowledgeVectorService.METADATA_TYPE, "knowledge",
                        KnowledgeVectorService.METADATA_CHUNK_ID, "c1",
                        KnowledgeVectorService.METADATA_DOCUMENT_ID, "d1"))
                .score(0.87)
                .build();
        Document memory = Document.builder()
                .id("m1").text("memory")
                .metadata(Map.of(KnowledgeVectorService.METADATA_TYPE, "memory"))
                .score(0.99)
                .build();
        Document fallbackId = Document.builder()
                .id("c2").text("chunk two")
                .metadata(Map.of(KnowledgeVectorService.METADATA_TYPE, "knowledge"))
                .build();
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(knowledge, memory, fallbackId));

        List<KnowledgeVectorService.VectorHit> hits = service.searchByQuery("query", 7, 0.3);

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(captor.capture());
        assertThat(captor.getValue().getQuery()).isEqualTo("query");
        assertThat(captor.getValue().getTopK()).isEqualTo(7);
        assertThat(captor.getValue().getSimilarityThreshold()).isEqualTo(0.3);

        assertThat(hits).hasSize(2);
        assertThat(hits.get(0).chunkId()).isEqualTo("c1");
        assertThat(hits.get(0).documentId()).isEqualTo("d1");
        assertThat(hits.get(0).score()).isEqualTo(0.87);
        assertThat(hits.get(0).metadata()).containsEntry(KnowledgeVectorService.METADATA_TYPE, "knowledge");
        assertThat(hits.get(1).chunkId()).isEqualTo("c2");
        assertThat(hits.get(1).score()).isGreaterThan(0.0);
    }

    @Test
    void searchByQueryDegradesWhenUnavailableThrowsOrQueryBlank() {
        assertThat(service.searchByQuery(" ", 5, 0.0)).isEmpty();
        assertThat(service.searchByQuery("q", 0, 0.0)).isEmpty();
        verify(vectorStore, never()).similaritySearch(any(SearchRequest.class));

        KnowledgeVectorService noStore = new KnowledgeVectorService();
        assertThat(noStore.searchByQuery("q", 5, 0.0)).isEmpty();

        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenThrow(new RuntimeException("pgvector down"));
        assertThat(service.searchByQuery("q", 5, 0.0)).isEmpty();
    }

    @Test
    void buildMetadataHandlesMissingOwnerAndDefaultsVisibility() {
        KnowledgeDocumentEntity doc = new KnowledgeDocumentEntity();
        doc.setId("d9");
        doc.setTitle("T");
        KnowledgeChunkEntity chunk = new KnowledgeChunkEntity();
        chunk.setId("c9");
        chunk.setDocumentId("d9");
        chunk.setChunkIndex(0);
        chunk.setContent("body");

        Map<String, Object> metadata = KnowledgeVectorService.buildMetadata(doc, chunk);

        assertThat(metadata)
                .containsEntry(KnowledgeVectorService.METADATA_TYPE, "knowledge")
                .containsEntry(KnowledgeVectorService.METADATA_VISIBILITY, "shared")
                .containsEntry(KnowledgeVectorService.METADATA_STATUS, "active")
                .containsEntry(KnowledgeVectorService.METADATA_TITLE, "T")
                .doesNotContainKey(KnowledgeVectorService.METADATA_OWNER_USER_ID);
    }
}
