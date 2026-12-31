package uct8086.ai.memory.persistence;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.service.MemoryVectorService;

class MySqlMemoryStoreTest {

    private MemoryMapper memoryMapper;
    private MemoryVectorService vectorService;
    private MySqlMemoryStore store;

    @BeforeEach
    void setUp() {
        memoryMapper = mock(MemoryMapper.class);
        vectorService = mock(MemoryVectorService.class);
        store = new MySqlMemoryStore(memoryMapper, vectorService);
    }

    @Test
    void saveNewEntryInsertsRowWithV1DefaultsAndIndexesVector() {
        when(memoryMapper.selectById(anyString())).thenReturn(null);
        when(memoryMapper.insert(any(MemoryEntity.class))).thenReturn(1);
        MemoryEntry entry = new MemoryEntry("m1", "preference", "Prefers Java",
                Instant.parse("2026-01-02T03:04:05Z"), Instant.parse("2026-01-02T03:04:06Z"));

        MemoryEntry saved = store.save(7L, entry);

        assertThat(saved).isSameAs(entry);
        ArgumentCaptor<MemoryEntity> captor = ArgumentCaptor.forClass(MemoryEntity.class);
        verify(memoryMapper).insert(captor.capture());
        MemoryEntity entity = captor.getValue();
        assertThat(entity.getUserId()).isEqualTo(7L);
        assertThat(entity.getScopeType()).isEqualTo("user");
        assertThat(entity.getScopeId()).isEqualTo("7");
        assertThat(entity.getKind()).isEqualTo("fact");
        assertThat(entity.getStatus()).isEqualTo("active");
        assertThat(entity.getImportance()).isEqualTo(3);
        assertThat(entity.getVerified()).isFalse();
        verify(vectorService).index(7L, entry);
    }

    @Test
    void saveExistingIdUpdatesRowAndReindexes() {
        MemoryEntity existing = MemoryEntity.from(7L, new MemoryEntry("preference", "Old"));
        existing.setId("m1");
        when(memoryMapper.selectById("m1")).thenReturn(existing);
        when(memoryMapper.updateById(any(MemoryEntity.class))).thenReturn(1);
        MemoryEntry entry = new MemoryEntry("m1", "preference", "New",
                Instant.now(), Instant.now());

        store.save(7L, entry);

        verify(memoryMapper).updateById(any(MemoryEntity.class));
        verify(memoryMapper, never()).insert(any(MemoryEntity.class));
        verify(vectorService).index(7L, entry);
    }

    @Test
    void deleteRemovesVectorOnlyWhenRowDeleted() {
        when(memoryMapper.delete(any())).thenReturn(1);
        assertThat(store.delete(7L, "m1")).isTrue();
        verify(vectorService).delete(7L, "m1");

        when(memoryMapper.delete(any())).thenReturn(0);
        assertThat(store.delete(7L, "missing")).isFalse();
        verify(vectorService, never()).delete(7L, "missing");
    }

    @Test
    void clearDeletesRowsAndAllVectorEntries() {
        MemoryEntity e1 = MemoryEntity.from(7L, new MemoryEntry("general", "one"));
        e1.setId("m1");
        MemoryEntity e2 = MemoryEntity.from(7L, new MemoryEntry("general", "two"));
        e2.setId("m2");
        when(memoryMapper.selectList(any())).thenReturn(List.of(e1, e2));
        when(memoryMapper.delete(any())).thenReturn(2);

        store.clear(7L);

        verify(vectorService).delete(7L, "m1");
        verify(vectorService).delete(7L, "m2");
    }

    @Test
    void getAllMapsActiveEntitiesWithAllFields() {
        MemoryEntry base = new MemoryEntry("preference", "Prefers Java", "preference",
                "consolidator", 4, "session=s1;msg=1-4", false);
        MemoryEntity entity = MemoryEntity.from(7L, base);
        entity.setId("m1");
        entity.setContentHash("abc123");
        entity.setCreatedAt(LocalDateTime.now().minusDays(1));
        entity.setUpdatedAt(LocalDateTime.now());
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(entity));

        List<MemoryEntry> entries = store.getAll(7L);

        assertThat(entries).hasSize(1);
        MemoryEntry entry = entries.get(0);
        assertThat(entry.id()).isEqualTo("m1");
        assertThat(entry.category()).isEqualTo("preference");
        assertThat(entry.kind()).isEqualTo("preference");
        assertThat(entry.sourceType()).isEqualTo("consolidator");
        assertThat(entry.sourceRef()).isEqualTo("session=s1;msg=1-4");
        assertThat(entry.importance()).isEqualTo(4);
        assertThat(entry.verified()).isFalse();
        assertThat(entry.createdAt()).isNotNull();
        assertThat(entry.updatedAt()).isNotNull();
    }

    @Test
    void memoryEntityRoundTripPreservesAllV1Fields() {
        Instant t = Instant.parse("2026-01-02T03:04:05.123Z");
        MemoryEntry entry = new MemoryEntry(
                "m1", "preference", "Prefers Java", t, t.plusSeconds(10),
                "user", "7", "preference", "active", "tool_verified", "s1",
                4, true, 0.9, "old-id", "hash-value", 2, t.minusSeconds(5),
                t.minusSeconds(60), null, null);

        MemoryEntity entity = MemoryEntity.from(7L, entry);

        assertThat(entity.getUserId()).isEqualTo(7L);
        assertThat(entity.getScopeType()).isEqualTo("user");
        assertThat(entity.getScopeId()).isEqualTo("7");
        assertThat(entity.getKind()).isEqualTo("preference");
        assertThat(entity.getStatus()).isEqualTo("active");
        assertThat(entity.getSourceType()).isEqualTo("tool_verified");
        assertThat(entity.getSourceRef()).isEqualTo("s1");
        assertThat(entity.getImportance()).isEqualTo(4);
        assertThat(entity.getVerified()).isTrue();
        assertThat(entity.getConfidence()).isEqualTo(0.9);
        assertThat(entity.getSupersedesId()).isEqualTo("old-id");
        assertThat(entity.getContentHash()).isEqualTo("hash-value");
        assertThat(entity.getAccessCount()).isEqualTo(2);
        assertThat(entity.toEntry()).isEqualTo(entry);
    }

    @Test
    void legacyEntityWithNullV1ColumnsMapsToSafeDefaults() {
        MemoryEntity legacy = new MemoryEntity();
        legacy.setId("legacy");
        legacy.setUserId(7L);
        legacy.setCategory("general");
        legacy.setContent("Old memory");
        legacy.setCreatedAt(LocalDateTime.now().minusDays(2));
        legacy.setUpdatedAt(LocalDateTime.now().minusDays(1));

        MemoryEntry entry = legacy.toEntry();

        assertThat(entry.scopeType()).isEqualTo("user");
        assertThat(entry.scopeId()).isEmpty();
        assertThat(entry.kind()).isEqualTo("fact");
        assertThat(entry.status()).isEqualTo("active");
        assertThat(entry.sourceType()).isEqualTo("user_stated");
        assertThat(entry.importance()).isEqualTo(3);
        assertThat(entry.verified()).isFalse();
        assertThat(entry.accessCount()).isZero();
        assertThat(entry.createdAt()).isNotNull();
    }
}
