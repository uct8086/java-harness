package uct8086.ai.memory.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.vector.PgDerivedVectorStore;
import uct8086.ai.vector.VectorQueryFilter;
import uct8086.ai.vector.VectorUpsertResult;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.persistence.MemoryEntity;
import uct8086.ai.memory.persistence.MemoryMapper;

class MemoryVectorServiceFilterTest {

    private MemoryMapper memoryMapper;
    private PgDerivedVectorStore derivedStore;
    private MemoryVectorService service;

    @BeforeEach
    void setUp() {
        memoryMapper = mock(MemoryMapper.class);
        derivedStore = mock(PgDerivedVectorStore.class);
        when(derivedStore.isEnabled()).thenReturn(true);
        when(derivedStore.isAvailable()).thenReturn(true);
        service = new MemoryVectorService(memoryMapper);
        ReflectionTestUtils.setField(service, "vectorStore", derivedStore);
    }

    private static Document memoryDoc(String id, long userId) {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put(MemoryVectorService.METADATA_TYPE, MemoryVectorService.METADATA_TYPE_MEMORY);
        metadata.put(MemoryVectorService.METADATA_USER_ID, userId);
        metadata.put(MemoryVectorService.METADATA_MEMORY_ID, id);
        metadata.put(MemoryVectorService.METADATA_CATEGORY, "preference");
        metadata.put(MemoryVectorService.METADATA_KIND, "fact");
        metadata.put(MemoryVectorService.METADATA_STATUS, "active");
        metadata.put(MemoryVectorService.METADATA_SCOPE_TYPE, "user");
        metadata.put(MemoryVectorService.METADATA_SCOPE_ID, String.valueOf(userId));
        return new Document(id, "", metadata);
    }

    private static MemoryEntity activeEntity(String id, long userId, String content) {
        MemoryEntry base = new MemoryEntry("preference", content, "fact", "user_stated", 3, null, false);
        MemoryEntity entity = MemoryEntity.from(userId, base);
        entity.setId(id);
        entity.setContentHash("hash-" + id);
        entity.setCreatedAt(LocalDateTime.now().minusDays(1));
        entity.setUpdatedAt(LocalDateTime.now());
        return entity;
    }

    @Test
    void searchPushesUserAndScopeFiltersIntoDerivedStoreAndHydratesFromMySql() {
        Document hit = memoryDoc("m1", 7L);
        when(derivedStore.similaritySearch(any(SearchRequest.class), any(VectorQueryFilter.class)))
                .thenReturn(List.of(hit));
        when(memoryMapper.selectById("m1")).thenReturn(activeEntity("m1", 7L, "Prefers Java"));

        List<MemoryEntry> results = service.search(7L, "java", 5);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).content()).isEqualTo("Prefers Java");
        ArgumentCaptor<SearchRequest> requestCaptor = ArgumentCaptor.forClass(SearchRequest.class);
        ArgumentCaptor<VectorQueryFilter> filterCaptor = ArgumentCaptor.forClass(VectorQueryFilter.class);
        verify(derivedStore).similaritySearch(requestCaptor.capture(), filterCaptor.capture());
        assertThat(filterCaptor.getValue()).isEqualTo(VectorQueryFilter.memory(7L));
        assertThat(requestCaptor.getValue().getTopK()).isGreaterThanOrEqualTo(5);
        verify(derivedStore, never()).similaritySearch(any(SearchRequest.class));
    }

    @Test
    void indexUsesIdempotentUpsertWithContentHashMetadata() {
        when(derivedStore.upsert(anyList(), eq(false))).thenReturn(VectorUpsertResult.ok(1, 0));
        MemoryEntry entry = activeEntity("m1", 7L, "Prefers Java").toEntry();

        service.index(7L, entry);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(derivedStore).upsert(captor.capture(), eq(false));
        Document doc = captor.getValue().get(0);
        assertThat(doc.getId()).isEqualTo("m1");
        assertThat(doc.getMetadata())
                .containsEntry(MemoryVectorService.METADATA_CONTENT_HASH, "hash-m1")
                .containsEntry(MemoryVectorService.METADATA_MEMORY_ID, "m1")
                .containsEntry(MemoryVectorService.METADATA_USER_ID, 7L);
        verify(derivedStore, never()).add(anyList());
    }

    @Test
    void disabledDerivedStoreDegradesSafelyForSearchIndexDeleteAndBackfill() {
        when(derivedStore.isEnabled()).thenReturn(false);
        when(derivedStore.isAvailable()).thenReturn(false);

        assertThat(service.isAvailable()).isFalse();
        assertThat(service.search(7L, "java", 5)).isEmpty();
        assertThat(service.findSimilar(7L, "java", 5, 0.8)).isEmpty();
        MemoryEntry entry = activeEntity("m1", 7L, "Prefers Java").toEntry();
        assertThat(service.indexWithResult(7L, entry, false).success()).isTrue();
        service.index(7L, entry);
        service.delete(7L, "m1");
        assertThat(service.reindexMissingVectors(7L, List.of(entry))).isZero();
        verify(derivedStore, never()).upsert(anyList(), anyBoolean());
        verify(derivedStore, never()).delete(anyList());
        verify(derivedStore, never()).similaritySearch(any(SearchRequest.class));
    }

    @Test
    void reindexQueriesModelAndDimensionsWhenPropertiesConfigured() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ReflectionTestUtils.setField(service, "pgVectorJdbcTemplate", jdbc);
        HarnessProperties properties = new HarnessProperties();
        properties.getVector().setEmbeddingModel("bge-m3");
        properties.getVector().setDimensions(1024);
        ReflectionTestUtils.setField(service, "properties", properties);
        VectorStore plainStore = mock(VectorStore.class);
        ReflectionTestUtils.setField(service, "vectorStore", plainStore);

        MemoryEntry existing = activeEntity("m1", 7L, "existing").toEntry();
        MemoryEntry missing = activeEntity("m2", 7L, "missing").toEntry();
        when(jdbc.queryForList(anyString(), eq(String.class), eq("7"), eq("bge-m3"), eq(1024)))
                .thenReturn(List.of("m1"));

        int indexed = service.reindexMissingVectors(7L, List.of(existing, missing));

        assertThat(indexed).isEqualTo(1);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForList(sqlCaptor.capture(), eq(String.class), eq("7"), eq("bge-m3"), eq(1024));
        assertThat(sqlCaptor.getValue())
                .contains("FROM public.harness_vector_index")
                .contains("source_type = 'memory'")
                .contains("embedding_model = ?")
                .contains("dimensions = ?");
        verify(plainStore).add(anyList());
    }
}
