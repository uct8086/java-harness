package uct8086.ai.memory;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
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

class MemoryVectorServiceTest {

    private MemoryMapper memoryMapper;
    private VectorStore vectorStore;
    private MemoryVectorService service;

    @BeforeEach
    void setUp() {
        memoryMapper = mock(MemoryMapper.class);
        vectorStore = mock(VectorStore.class);
        service = new MemoryVectorService(memoryMapper);
        ReflectionTestUtils.setField(service, "vectorStore", vectorStore);
    }

    private Document memoryDoc(String memoryId, long userId) {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put(MemoryVectorService.METADATA_TYPE, MemoryVectorService.METADATA_TYPE_MEMORY);
        metadata.put(MemoryVectorService.METADATA_USER_ID, userId);
        metadata.put(MemoryVectorService.METADATA_MEMORY_ID, memoryId);
        metadata.put(MemoryVectorService.METADATA_CATEGORY, "preference");
        metadata.put(MemoryVectorService.METADATA_KIND, "preference");
        metadata.put(MemoryVectorService.METADATA_STATUS, "active");
        metadata.put(MemoryVectorService.METADATA_SCOPE_TYPE, "user");
        metadata.put(MemoryVectorService.METADATA_SCOPE_ID, String.valueOf(userId));
        return new Document(memoryId, "content-" + memoryId, metadata);
    }

    private Document docWithMetadata(String id, Map<String, Object> metadata) {
        return new Document(id, "content-" + id, metadata);
    }

    private MemoryEntity activeEntity(String id, long userId, String content) {
        MemoryEntry base = new MemoryEntry("preference", content, "preference",
                "user_stated", 4, null, true);
        MemoryEntity e = MemoryEntity.from(userId, base);
        e.setId(id);
        e.setContentHash("hash-" + id);
        e.setCreatedAt(LocalDateTime.now().minusDays(1));
        e.setUpdatedAt(LocalDateTime.now());
        return e;
    }

    @Test
    void indexAddsDocumentWithFullMemoryMetadata() {
        MemoryEntry entry = new MemoryEntry("preference", "Prefers Java", "preference",
                "consolidator", 4, "s1", true);
        entry = new MemoryEntry("m1", entry.category(), entry.content(), entry.createdAt(),
                entry.updatedAt(), "user", "7", entry.kind(), "active", entry.sourceType(),
                entry.sourceRef(), 4, true, null, null, "hash", 0, null, entry.createdAt(),
                null, null);

        service.index(7L, entry);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(captor.capture());
        Document doc = captor.getValue().get(0);
        assertThat(doc.getId()).isEqualTo("m1");
        assertThat(doc.getText()).isEqualTo("Prefers Java");
        assertThat(doc.getMetadata())
                .containsEntry(MemoryVectorService.METADATA_TYPE, MemoryVectorService.METADATA_TYPE_MEMORY)
                .containsEntry(MemoryVectorService.METADATA_USER_ID, 7L)
                .containsEntry(MemoryVectorService.METADATA_MEMORY_ID, "m1")
                .containsEntry(MemoryVectorService.METADATA_STATUS, "active")
                .containsEntry(MemoryVectorService.METADATA_SCOPE_TYPE, "user")
                .containsEntry(MemoryVectorService.METADATA_SCOPE_ID, "7");
    }

    @Test
    void searchFiltersTypeUserStatusScopeAndHydratesFromMySql() {
        Document active = memoryDoc("m1", 7L);
        Document forgotten = docWithMetadata("m2", Map.of(
                MemoryVectorService.METADATA_TYPE, MemoryVectorService.METADATA_TYPE_MEMORY,
                MemoryVectorService.METADATA_USER_ID, 7L,
                MemoryVectorService.METADATA_MEMORY_ID, "m2",
                MemoryVectorService.METADATA_STATUS, "forgotten"));
        Document otherUser = memoryDoc("m3", 8L);
        Document knowledge = docWithMetadata("kb1", Map.of("source", "wiki"));
        Document orphan = memoryDoc("m4", 7L);

        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(active, forgotten, otherUser, knowledge, orphan));
        when(memoryMapper.selectById("m1")).thenReturn(activeEntity("m1", 7L, "Hydrated memory one"));
        when(memoryMapper.selectById("m4")).thenReturn(null);

        List<MemoryEntry> results = service.search(7L, "java", 5);

        assertThat(results).hasSize(1);
        MemoryEntry entry = results.get(0);
        assertThat(entry.id()).isEqualTo("m1");
        assertThat(entry.content()).isEqualTo("Hydrated memory one");
        assertThat(entry.createdAt()).isNotNull();
        assertThat(entry.updatedAt()).isNotNull();
        verify(memoryMapper).selectById("m1");
        verify(memoryMapper).selectById("m4");
        verify(memoryMapper, never()).selectById("m2");
        verify(memoryMapper, never()).selectById("m3");
    }

    @Test
    void searchSkipsEntityOwnedByAnotherUserOrDeletedInDb() {
        Document active = memoryDoc("m1", 7L);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(active));
        MemoryEntity otherUser = activeEntity("m1", 8L, "Other user");
        when(memoryMapper.selectById("m1")).thenReturn(otherUser);

        assertThat(service.search(7L, "q", 5)).isEmpty();

        MemoryEntity deleted = activeEntity("m1", 7L, "Deleted");
        deleted.setStatus("forgotten");
        when(memoryMapper.selectById("m1")).thenReturn(deleted);
        assertThat(service.search(7L, "q", 5)).isEmpty();
    }

    @Test
    void searchReturnsEmptyWhenQueryBlankOrVectorStoreUnavailable() {
        assertThat(service.search(7L, "  ", 5)).isEmpty();
        verify(vectorStore, never()).similaritySearch(any(SearchRequest.class));

        MemoryVectorService noVector = new MemoryVectorService(memoryMapper);
        assertThat(noVector.isAvailable()).isFalse();
        assertThat(noVector.search(7L, "q", 5)).isEmpty();
        noVector.delete(7L, "m1");
        noVector.index(7L, new MemoryEntry("general", "fact"));
    }

    @Test
    void deleteDeletesByDocumentIdAndSwallowsFailures() {
        doThrow(new RuntimeException("vector db error")).when(vectorStore).delete(anyList());

        service.delete(7L, "m1");

        verify(vectorStore).delete(List.of("m1"));
    }

    @Test
    void searchDegradesGracefullyWhenVectorStoreThrows() {
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenThrow(new RuntimeException("pgvector down"));

        assertThat(service.search(7L, "java", 5)).isEmpty();
    }
}
