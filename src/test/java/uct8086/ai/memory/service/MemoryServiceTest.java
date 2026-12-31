package uct8086.ai.memory.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uct8086.ai.core.config.HarnessProperties;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.memory.merge.MemoryMergeAdvisor;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.model.MemoryHistoryEntry;
import uct8086.ai.memory.model.MemoryKind;
import uct8086.ai.memory.model.MemorySearchOptions;
import uct8086.ai.memory.model.MemorySearchResult;
import uct8086.ai.memory.model.MemorySourceType;
import uct8086.ai.memory.model.MemoryValidationException;
import uct8086.ai.memory.persistence.MemoryEntity;
import uct8086.ai.memory.persistence.MemoryHistoryEntity;
import uct8086.ai.memory.persistence.MemoryHistoryMapper;
import uct8086.ai.memory.persistence.MemoryMapper;
import uct8086.ai.memory.support.MemorySanitizer;

class MemoryServiceTest {

    private MemoryMapper memoryMapper;
    private MemoryHistoryMapper historyMapper;
    private MemoryVectorService vectorService;
    private MemoryMergeAdvisor mergeAdvisor;
    private MemorySanitizer sanitizer;
    private ObjectMapper objectMapper;
    private HarnessProperties properties;
    private MemoryService service;

    @BeforeEach
    void setUp() {
        memoryMapper = mock(MemoryMapper.class);
        historyMapper = mock(MemoryHistoryMapper.class);
        vectorService = mock(MemoryVectorService.class);
        mergeAdvisor = mock(MemoryMergeAdvisor.class);
        sanitizer = new MemorySanitizer();
        objectMapper = JsonMapper.builder().findAndAddModules().build();
        properties = new HarnessProperties();
        service = new MemoryService(memoryMapper, historyMapper, vectorService, mergeAdvisor,
                sanitizer, objectMapper, properties);
    }

    private MemoryEntity entity(String id, Long userId, String category, String content,
                                String kind, int importance, boolean verified, String status) {
        MemoryEntry base = new MemoryEntry(category, content, kind,
                MemorySourceType.USER_STATED.value(), importance, null, verified);
        MemoryEntity e = MemoryEntity.from(userId, base);
        e.setId(id);
        e.setContentHash(sanitizer.hash(content));
        e.setStatus(status);
        e.setCreatedAt(LocalDateTime.now().minusDays(1));
        e.setUpdatedAt(LocalDateTime.now().minusHours(1));
        return e;
    }

    @Test
    void saveNewNormalizesContentWritesHistoryAndSyncsVector() {
        when(memoryMapper.findActiveByUserIdAndContentHash(eq(7L), anyString())).thenReturn(List.of());
        when(memoryMapper.insert(any(MemoryEntity.class))).thenReturn(1);

        MemoryEntry entry = new MemoryEntry(" preference ", "  Prefers   Chinese  ",
                MemoryKind.PREFERENCE.value(), MemorySourceType.USER_STATED.value(), 4, "s1", false);
        MemoryEntry saved = service.save(7L, entry, "user", "s1", "manual save");

        assertThat(saved.content()).isEqualTo("Prefers Chinese");
        assertThat(saved.category()).isEqualTo("preference");
        assertThat(saved.scopeType()).isEqualTo("user");
        assertThat(saved.scopeId()).isEqualTo("7");
        assertThat(saved.status()).isEqualTo("active");
        assertThat(saved.kind()).isEqualTo("preference");
        assertThat(saved.importance()).isEqualTo(4);
        assertThat(saved.sourceRef()).isEqualTo("s1");
        assertThat(saved.contentHash()).hasSize(64);

        ArgumentCaptor<MemoryEntity> entityCaptor = ArgumentCaptor.forClass(MemoryEntity.class);
        verify(memoryMapper).insert(entityCaptor.capture());
        assertThat(entityCaptor.getValue().getUserId()).isEqualTo(7L);
        assertThat(entityCaptor.getValue().getContent()).isEqualTo("Prefers Chinese");
        assertThat(entityCaptor.getValue().getContentHash()).isEqualTo(saved.contentHash());

        ArgumentCaptor<MemoryHistoryEntity> historyCaptor = ArgumentCaptor.forClass(MemoryHistoryEntity.class);
        verify(historyMapper).insert(historyCaptor.capture());
        assertThat(historyCaptor.getValue().getAction()).isEqualTo(MemoryHistoryEntry.ACTION_ADD);
        assertThat(historyCaptor.getValue().getUserId()).isEqualTo(7L);
        assertThat(historyCaptor.getValue().getBeforeJson()).isNull();
        assertThat(historyCaptor.getValue().getAfterJson()).contains("Prefers Chinese");

        verify(vectorService).index(7L, saved);
        verify(memoryMapper, never()).updateById(any(MemoryEntity.class));
    }

    @Test
    void saveDuplicateContentHashMergesIntoExistingWithoutInsert() {
        MemoryEntity existing = entity("m1", 7L, "general", "Prefers Chinese",
                "fact", 2, false, "active");
        MemoryEntry incoming = new MemoryEntry("preference", "Prefers   Chinese",
                "preference", "tool_verified", 5, "s2", true);

        when(memoryMapper.findActiveByUserIdAndContentHash(7L, sanitizer.hash("Prefers Chinese")))
                .thenReturn(List.of(existing));
        when(memoryMapper.updateById(any(MemoryEntity.class))).thenReturn(1);

        MemoryEntry saved = service.save(7L, incoming, "agent", "s2", "duplicate test");

        assertThat(saved.id()).isEqualTo("m1");
        assertThat(saved.importance()).isEqualTo(5);
        assertThat(saved.verified()).isTrue();
        assertThat(saved.kind()).isEqualTo("preference");
        assertThat(saved.category()).isEqualTo("preference");
        assertThat(saved.sourceType()).isEqualTo("tool_verified");

        verify(memoryMapper, never()).insert(any(MemoryEntity.class));
        verify(memoryMapper).updateById(any(MemoryEntity.class));
        ArgumentCaptor<MemoryHistoryEntity> historyCaptor = ArgumentCaptor.forClass(MemoryHistoryEntity.class);
        verify(historyMapper).insert(historyCaptor.capture());
        assertThat(historyCaptor.getValue().getAction()).isEqualTo(MemoryHistoryEntry.ACTION_UPDATE);
        assertThat(historyCaptor.getValue().getReason()).contains("dedupe");
        verify(vectorService).index(7L, saved);
    }

    @Test
    void saveExistingOwnedIdUpdatesRowWritesUpdateHistoryAndReindexes() {
        MemoryEntity existing = entity("m1", 7L, "general", "Old content",
                "fact", 2, false, "active");
        when(memoryMapper.selectById("m1")).thenReturn(existing);
        when(memoryMapper.updateById(any(MemoryEntity.class))).thenReturn(1);

        MemoryEntry incoming = new MemoryEntry("m1", "preference", "New content",
                existing.toEntry().createdAt(), Instant.now());
        MemoryEntry saved = service.save(7L, incoming, "user", "s1", "edit");

        assertThat(saved.id()).isEqualTo("m1");
        assertThat(saved.content()).isEqualTo("New content");
        assertThat(saved.category()).isEqualTo("preference");
        verify(memoryMapper).updateById(any(MemoryEntity.class));
        verify(memoryMapper, never()).insert(any(MemoryEntity.class));
        ArgumentCaptor<MemoryHistoryEntity> historyCaptor = ArgumentCaptor.forClass(MemoryHistoryEntity.class);
        verify(historyMapper).insert(historyCaptor.capture());
        assertThat(historyCaptor.getValue().getAction()).isEqualTo(MemoryHistoryEntry.ACTION_UPDATE);
        assertThat(historyCaptor.getValue().getReason()).isEqualTo("edit");
        verify(vectorService).index(7L, saved);
    }

    @Test
    void saveRejectsSecretBeforeTouchingStorage() {
        MemoryEntry entry = new MemoryEntry("general", "password=supersecret",
                "fact", "user_stated", 3, null, false);

        assertThatThrownBy(() -> service.save(7L, entry, "user", null, "secret"))
                .isInstanceOf(MemoryValidationException.class)
                .hasMessageContaining("密钥");

        verifyNoInteractions(memoryMapper, historyMapper, vectorService);
    }

    @Test
    void saveRejectsUpdatingAnotherUsersExistingId() {
        MemoryEntity other = entity("m1", 8L, "general", "Other user fact",
                "fact", 3, false, "active");
        when(memoryMapper.selectById("m1")).thenReturn(other);

        MemoryEntry entry = new MemoryEntry("m1", "general", "Try overwrite",
                Instant.now(), Instant.now());

        assertThatThrownBy(() -> service.save(7L, entry, "user", null, "cross user"))
                .isInstanceOf(MemoryValidationException.class)
                .hasMessageContaining("无权修改");

        verify(memoryMapper, never()).insert(any(MemoryEntity.class));
        verify(memoryMapper, never()).updateById(any(MemoryEntity.class));
        verifyNoInteractions(historyMapper, vectorService);
    }

    @Test
    void forgetSoftDeletesOwnedMemoryWritesHistoryAndDeletesVector() {
        MemoryEntity existing = entity("m1", 7L, "general", "Some fact",
                "fact", 3, false, "active");
        when(memoryMapper.selectById("m1")).thenReturn(existing);
        when(memoryMapper.markForgotten(eq(7L), eq("m1"), any(LocalDateTime.class))).thenReturn(1);

        boolean forgotten = service.forget(7L, "m1", "user", "test forget");

        assertThat(forgotten).isTrue();
        verify(memoryMapper).markForgotten(eq(7L), eq("m1"), any(LocalDateTime.class));
        verify(vectorService).delete(7L, "m1");
        ArgumentCaptor<MemoryHistoryEntity> historyCaptor = ArgumentCaptor.forClass(MemoryHistoryEntity.class);
        verify(historyMapper).insert(historyCaptor.capture());
        assertThat(historyCaptor.getValue().getAction()).isEqualTo(MemoryHistoryEntry.ACTION_FORGET);
        assertThat(historyCaptor.getValue().getAfterJson()).contains("\"status\":\"forgotten\"");
    }

    @Test
    void forgetRejectsMemoryOwnedByAnotherUser() {
        MemoryEntity other = entity("m1", 8L, "general", "Other fact",
                "fact", 3, false, "active");
        when(memoryMapper.selectById("m1")).thenReturn(other);

        assertThat(service.forget(7L, "m1", "user", "cross user")).isFalse();

        verify(memoryMapper, never()).markForgotten(anyLong(), anyString(), any());
        verifyNoInteractions(historyMapper, vectorService);
    }

    @Test
    void restoreReactivatesMemoryWritesHistoryAndReindexesVector() {
        MemoryEntity forgotten = entity("m1", 7L, "preference", "Prefers Vim",
                "preference", 4, false, "forgotten");
        forgotten.setDeletedAt(LocalDateTime.now().minusMinutes(5));
        forgotten.setValidTo(LocalDateTime.now().minusMinutes(5));
        when(memoryMapper.selectById("m1")).thenReturn(forgotten);
        when(memoryMapper.markRestored(eq(7L), eq("m1"), any(LocalDateTime.class))).thenReturn(1);

        MemoryEntry restored = service.restore(7L, "m1", "user", "s1", "restore test");

        assertThat(restored).isNotNull();
        assertThat(restored.status()).isEqualTo("active");
        assertThat(restored.deletedAt()).isNull();
        assertThat(restored.validTo()).isNull();
        verify(memoryMapper).markRestored(eq(7L), eq("m1"), any(LocalDateTime.class));
        verify(vectorService).index(eq(7L), eq(restored));
        ArgumentCaptor<MemoryHistoryEntity> historyCaptor = ArgumentCaptor.forClass(MemoryHistoryEntity.class);
        verify(historyMapper).insert(historyCaptor.capture());
        assertThat(historyCaptor.getValue().getAction()).isEqualTo(MemoryHistoryEntry.ACTION_RESTORE);
    }

    @Test
    void restoreReturnsNullForAnotherUsersMemory() {
        MemoryEntity other = entity("m1", 8L, "fact", "Other fact",
                "fact", 3, false, "forgotten");
        when(memoryMapper.selectById("m1")).thenReturn(other);

        assertThat(service.restore(7L, "m1", "user", null, "cross user")).isNull();
        verify(memoryMapper, never()).markRestored(anyLong(), anyString(), any());
        verifyNoInteractions(historyMapper, vectorService);
    }

    @Test
    void supersedeMarksOldRowInsertsNewLinkedRowAndWritesBothHistories() {
        MemoryEntity old = entity("old1", 7L, "rule", "Old rule",
                "rule", 3, false, "active");
        when(memoryMapper.selectById("old1")).thenReturn(old);
        when(memoryMapper.markSuperseded(eq(7L), eq("old1"), any(LocalDateTime.class))).thenReturn(1);
        when(memoryMapper.insert(any(MemoryEntity.class))).thenReturn(1);

        MemoryEntry newEntry = new MemoryEntry("rule", "New rule", "rule",
                "user_stated", 5, "s1", true);
        MemoryEntry created = service.supersede(7L, "old1", newEntry, "agent", "s1", "rule changed");

        assertThat(created.id()).isNotEqualTo("old1");
        assertThat(created.supersedesId()).isEqualTo("old1");
        assertThat(created.status()).isEqualTo("active");
        verify(memoryMapper).markSuperseded(eq(7L), eq("old1"), any(LocalDateTime.class));
        ArgumentCaptor<MemoryEntity> entityCaptor = ArgumentCaptor.forClass(MemoryEntity.class);
        verify(memoryMapper).insert(entityCaptor.capture());
        assertThat(entityCaptor.getValue().getSupersedesId()).isEqualTo("old1");
        ArgumentCaptor<MemoryHistoryEntity> historyCaptor = ArgumentCaptor.forClass(MemoryHistoryEntity.class);
        verify(historyMapper, times(2)).insert(historyCaptor.capture());
        assertThat(historyCaptor.getAllValues())
                .extracting(MemoryHistoryEntity::getAction)
                .containsExactly(MemoryHistoryEntry.ACTION_SUPERSEDE, MemoryHistoryEntry.ACTION_ADD);
        verify(vectorService).delete(7L, "old1");
        verify(vectorService).index(7L, created);
    }

    @Test
    void mergeDuplicateSupersedesDuplicateAndRemovesItsVector() {
        MemoryEntity keeper = entity("keeper", 7L, "fact", "Fact", "fact", 4, true, "active");
        MemoryEntity duplicate = entity("dup", 7L, "fact", "Fact", "fact", 2, false, "active");
        when(memoryMapper.selectById("keeper")).thenReturn(keeper);
        when(memoryMapper.selectById("dup")).thenReturn(duplicate);
        when(memoryMapper.markSuperseded(eq(7L), eq("dup"), any(LocalDateTime.class))).thenReturn(1);

        boolean merged = service.mergeDuplicate(7L, "keeper", "dup", "maintenance", "dupe");

        assertThat(merged).isTrue();
        verify(memoryMapper).markSuperseded(eq(7L), eq("dup"), any(LocalDateTime.class));
        verify(vectorService).delete(7L, "dup");
        ArgumentCaptor<MemoryHistoryEntity> historyCaptor = ArgumentCaptor.forClass(MemoryHistoryEntity.class);
        verify(historyMapper).insert(historyCaptor.capture());
        assertThat(historyCaptor.getValue().getAction()).isEqualTo(MemoryHistoryEntry.ACTION_MERGE);
        assertThat(historyCaptor.getValue().getReason()).contains("keeper");
    }

    @Test
    void searchUsesVectorAndAlwaysQueriesKeywordTokens() {
        properties.getMemory().setVectorSearchEnabled(true);
        MemoryEntry hit = new MemoryEntry("m1", "general", "Prefers Java",
                Instant.now(), Instant.now());
        when(vectorService.isAvailable()).thenReturn(true);
        when(vectorService.search(eq(7L), eq("java"), anyInt())).thenReturn(List.of(hit));
        when(memoryMapper.searchByTokens(eq(7L), anyList(), anyInt())).thenReturn(List.of());

        MemorySearchResult result = service.search(7L, "java", 1);

        assertThat(result.strategy()).isEqualTo("vector");
        assertThat(result.entries()).containsExactly(hit);
        assertThat(result.totalCandidates()).isEqualTo(1);
        verify(memoryMapper).searchByTokens(eq(7L), eq(List.of("java")), anyInt());
        verify(memoryMapper, never()).searchByUserId(anyLong(), anyString());
        verify(memoryMapper).incrementAccess(eq(7L), eq("m1"), any(LocalDateTime.class));
    }

    @Test
    void searchFallsBackToKeywordWhenVectorUnavailableAndAppliesFiltersAndRanking() {
        when(vectorService.isAvailable()).thenReturn(false);
        MemoryEntity low = entity("low", 7L, "general", "Java is used for scripts",
                "fact", 2, false, "active");
        MemoryEntity high = entity("high", 7L, "preference", "Prefers Java",
                "preference", 5, true, "active");
        MemoryEntity otherKind = entity("other", 7L, "general", "Java notes",
                "fact", 4, false, "active");
        when(memoryMapper.searchByTokens(eq(7L), eq(List.of("java")), anyInt()))
                .thenReturn(List.of(low, otherKind, high));

        MemorySearchResult result = service.search(7L, "Java",
                new MemorySearchOptions(5, "preference", "preference"));

        assertThat(result.strategy()).isEqualTo("keyword");
        assertThat(result.entries()).extracting(MemoryEntry::id).containsExactly("high");
        assertThat(result.entries().get(0).createdAt()).isNotNull();
        verify(memoryMapper, never()).incrementAccess(eq(7L), eq("low"), any());
        verify(memoryMapper, never()).incrementAccess(eq(7L), eq("other"), any());
        verify(memoryMapper).incrementAccess(eq(7L), eq("high"), any(LocalDateTime.class));
    }

    @Test
    void searchDegradesToKeywordWhenVectorSearchThrows() {
        when(vectorService.isAvailable()).thenReturn(true);
        when(vectorService.search(eq(7L), eq("Java"), anyInt()))
                .thenThrow(new RuntimeException("pgvector down"));
        MemoryEntity entity = entity("m1", 7L, "fact", "Uses Java 21",
                "fact", 4, false, "active");
        when(memoryMapper.searchByTokens(eq(7L), eq(List.of("java")), anyInt()))
                .thenReturn(List.of(entity));

        MemorySearchResult result = service.search(7L, "Java", 5);

        assertThat(result.strategy()).isEqualTo("keyword");
        assertThat(result.entries()).extracting(MemoryEntry::id).containsExactly("m1");
    }

    @Test
    void searchTruncatesToTopKByPriority() {
        when(vectorService.isAvailable()).thenReturn(false);
        MemoryEntity low = entity("low", 7L, "general", "Fact low",
                "fact", 1, false, "active");
        MemoryEntity mid = entity("mid", 7L, "general", "Fact mid",
                "fact", 3, false, "active");
        MemoryEntity high = entity("high", 7L, "general", "Fact high",
                "fact", 5, true, "active");
        when(memoryMapper.searchByTokens(eq(7L), eq(List.of("fact")), anyInt()))
                .thenReturn(List.of(low, mid, high));

        MemorySearchResult result = service.search(7L, "Fact", 2);

        assertThat(result.entries()).extracting(MemoryEntry::id).containsExactly("high", "mid");
        assertThat(result.totalCandidates()).isEqualTo(3);
    }

    @Test
    void searchUsesHybridStrategyWhenVectorFillsPartOfTopK() {
        when(vectorService.isAvailable()).thenReturn(true);
        MemoryEntry vectorHit = new MemoryEntry("m1", "general", "Vector match",
                Instant.now(), Instant.now());
        when(vectorService.search(eq(7L), eq("Java"), anyInt())).thenReturn(List.of(vectorHit));
        MemoryEntity keywordEntity = entity("m2", 7L, "preference", "Keyword match",
                "preference", 5, true, "active");
        keywordEntity.setContent("Java keyword match");
        when(memoryMapper.searchByTokens(eq(7L), eq(List.of("java")), anyInt()))
                .thenReturn(List.of(keywordEntity));

        MemorySearchResult result = service.search(7L, "Java", 2);

        assertThat(result.strategy()).isEqualTo("hybrid");
        assertThat(result.entries()).extracting(MemoryEntry::id).containsExactlyInAnyOrder("m1", "m2");
        verify(memoryMapper).incrementAccess(eq(7L), eq("m1"), any(LocalDateTime.class));
        verify(memoryMapper).incrementAccess(eq(7L), eq("m2"), any(LocalDateTime.class));
    }

    @Test
    void searchRanksHighlyRelevantNewMemoryAboveHighPriorityUnrelatedMemories() {
        properties.getMemory().setVectorSearchEnabled(true);
        MemoryEntity starbucks = entity("d8c65879-3d94-453d-b51e-4a05303b8674", 7L, "profile",
                "截止2027年1月18号之前，我都还是星巴克中国任职。星巴克中国年假是12.5天，根据职级和年限增长。",
                "fact", 3, false, "active");
        List<MemoryEntity> oldHighPriority = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) {
            oldHighPriority.add(entity("old-" + i, 7L, "general",
                    "旧的高优先级总结记忆 #" + i, "fact", 5, true, "active"));
        }
        List<MemoryEntry> vectorOrder = new java.util.ArrayList<>();
        for (MemoryEntity old : oldHighPriority) {
            vectorOrder.add(old.toEntry());
        }
        vectorOrder.add(starbucks.toEntry());

        when(vectorService.isAvailable()).thenReturn(true);
        when(vectorService.search(eq(7L), anyString(), anyInt())).thenReturn(vectorOrder);
        when(memoryMapper.searchByTokens(eq(7L), anyList(), anyInt())).thenReturn(List.of(starbucks));

        MemorySearchResult result = service.search(7L, "我目前在星巴克，星巴克年假有几天？", 8);

        assertThat(result.strategy()).isEqualTo("hybrid");
        assertThat(result.entries()).extracting(MemoryEntry::id)
                .contains(starbucks.getId());
        assertThat(result.entries().get(0).id()).isEqualTo(starbucks.getId());
        assertThat(result.totalCandidates()).isEqualTo(9);
    }

    @Test
    void extractQueryTokensBuildsBoundedLatinTokensAndCjkBigrams() {
        List<String> tokens = MemoryService.extractQueryTokens("我目前在星巴克，星巴克年假有几天？");
        assertThat(tokens).contains("星巴", "巴克", "年假").hasSizeLessThanOrEqualTo(16);
        assertThat(tokens).doesNotContain("我目前在星巴克，星巴克年假有几天？");
        assertThat(MemoryService.extractQueryTokens("Java 21, ... ---"))
                .containsExactly("java", "21");
        assertThat(MemoryService.extractQueryTokens("一二三四五六七八九十一二三四五六七八九十"))
                .hasSizeLessThanOrEqualTo(16);
        assertThat(MemoryService.extractQueryTokens("  ")).isEmpty();
        assertThat(MemoryService.extractQueryTokens(null)).isEmpty();
        assertThat(MemoryService.sanitizeAndEscapeLikeToken("a_b")).isEqualTo("a\\_b");
        assertThat(MemoryService.sanitizeAndEscapeLikeToken("a'; DROP TABLE x;--"))
                .doesNotContain("'", ";", " ");
    }

    @Test
    void extractQueryTokensFiltersGenericStopwordsWithoutChangingQuery() {
        List<String> tokens = MemoryService.extractQueryTokens("公司病假有几天？");
        assertThat(tokens).contains("病假");
        assertThat(tokens).doesNotContain("公司", "有几", "几天");

        List<String> mixed = MemoryService.extractQueryTokens(
                "What is the 公司 目前 现在 请问 一下 怎么 什么 多少 这个 那个 是否 还是 可以 我想 我在 的 病假？");
        assertThat(mixed).contains("病假");
        assertThat(mixed).doesNotContain(
                "what", "is", "the", "公司", "目前", "现在", "请问", "一下", "怎么", "什么", "多少",
                "这个", "那个", "是否", "还是", "可以", "我想", "我在", "的");
    }

    @Test
    void searchDoesNotRecallGenericCompanyMemoryViaStopwordKeyword() {
        when(vectorService.isAvailable()).thenReturn(false);
        MemoryEntity generic = entity("generic-company", 7L, "general",
                "用户在某公司 Data 部门工作，负责数据平台建设。", "fact", 4, true, "active");
        MemoryEntity starbucks = entity("starbucks-sick", 7L, "profile",
                "截止 2027-1-18 之前仍在星巴克中国任职，带薪病假 6 天。", "fact", 3, false, "active");
        when(memoryMapper.searchByTokens(eq(7L), anyList(), anyInt()))
                .thenReturn(List.of(generic, starbucks));

        MemorySearchResult result = service.search(7L, "公司病假有几天？", 5);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> tokensCaptor = ArgumentCaptor.forClass(List.class);
        verify(memoryMapper).searchByTokens(eq(7L), tokensCaptor.capture(), anyInt());
        assertThat(tokensCaptor.getValue())
                .contains("病假")
                .doesNotContain("公司", "有几", "几天");
        // Java-side matching drops the generic memory: no effective token matches, only "公司" would.
        assertThat(result.entries()).extracting(MemoryEntry::id).containsExactly("starbucks-sick");
        assertThat(result.entries()).extracting(MemoryEntry::id).doesNotContain("generic-company");
        assertThat(result.strategy()).isEqualTo("keyword");
    }

    @Test
    void searchRanksStarbucksSickLeaveAboveVectorRecalledGenericCompanyMemory() {
        when(vectorService.isAvailable()).thenReturn(true);
        MemoryEntity generic = entity("generic-company", 7L, "general",
                "用户在某公司 Data 部门工作，负责数据平台建设。", "fact", 5, true, "active");
        MemoryEntity starbucks = entity("starbucks-sick", 7L, "profile",
                "截止 2027-1-18 之前仍在星巴克中国任职，带薪病假 6 天。", "fact", 3, false, "active");
        when(vectorService.search(eq(7L), eq("公司病假有几天？"), anyInt()))
                .thenReturn(List.of(generic.toEntry(), starbucks.toEntry()));
        when(memoryMapper.searchByTokens(eq(7L), anyList(), anyInt()))
                .thenReturn(List.of(generic, starbucks));

        MemorySearchResult result = service.search(7L, "公司病假有几天？", 5);

        assertThat(result.entries()).extracting(MemoryEntry::id)
                .containsExactly("starbucks-sick", "generic-company");
        assertThat(result.strategy()).isEqualTo("hybrid");
    }

    @Test
    void searchReturnsEmptyForBlankQuery() {
        MemorySearchResult result = service.search(7L, "   ", 5);
        assertThat(result.isEmpty()).isTrue();
        assertThat(result.strategy()).isEqualTo("none");
        verifyNoInteractions(memoryMapper, vectorService);
    }

    @Test
    void keywordRecallRanksStarbucksLoveLeaveMemoryFirstForRetrievalQuery() {
        when(vectorService.isAvailable()).thenReturn(false);
        MemoryEntity generic = entity("generic-company", 7L, "general",
                "用户在某公司 Data 部门工作，负责数据平台建设。", "fact", 5, true, "active");
        MemoryEntity starbucks = entity("d8c65879-3d94-453d-b51e-4a05303b8674", 7L, "profile",
                "截止 2027-1-18 之前仍在星巴克中国任职；星巴克中国有爱心假期，每年 3 天。",
                "fact", 3, false, "active");
        when(memoryMapper.searchByTokens(eq(7L), anyList(), anyInt()))
                .thenReturn(List.of(generic, starbucks));

        MemorySearchResult result = service.search(7L, "星巴克 爱心假呢？", 5);

        assertThat(result.strategy()).isEqualTo("keyword");
        assertThat(result.entries()).extracting(MemoryEntry::id)
                .containsExactly("d8c65879-3d94-453d-b51e-4a05303b8674");
        assertThat(result.entries().get(0).content()).contains("爱心假期");
    }

    @Test
    void vectorAndKeywordRecallRankStarbucksLoveLeaveFirstEvenWhenVectorReturnsItLast() {
        when(vectorService.isAvailable()).thenReturn(true);
        MemoryEntity generic = entity("generic-company", 7L, "general",
                "用户在某公司 Data 部门工作，负责数据平台建设。", "fact", 5, true, "active");
        MemoryEntity starbucks = entity("d8c65879-3d94-453d-b51e-4a05303b8674", 7L, "profile",
                "截止 2027-1-18 之前仍在星巴克中国任职；星巴克中国有爱心假期，每年 3 天。",
                "fact", 3, false, "active");
        when(vectorService.search(eq(7L), eq("星巴克 爱心假呢？"), anyInt()))
                .thenReturn(List.of(generic.toEntry(), starbucks.toEntry()));
        when(memoryMapper.searchByTokens(eq(7L), anyList(), anyInt()))
                .thenReturn(List.of(generic, starbucks));

        MemorySearchResult result = service.search(7L, "星巴克 爱心假呢？", 5);

        assertThat(result.strategy()).isEqualTo("hybrid");
        assertThat(result.entries().get(0).id()).isEqualTo("d8c65879-3d94-453d-b51e-4a05303b8674");
        assertThat(result.entries().get(0).content()).contains("爱心假期");
    }

    @Test
    void historyMapsEntitiesToEntries() {
        MemoryHistoryEntity row = MemoryHistoryEntity.from(7L, "m1",
                MemoryHistoryEntry.ACTION_ADD, null, "{\"id\":\"m1\"}", "user", "s1", "created", true);
        row.setId(1L);
        when(historyMapper.findByUserIdAndMemoryIdOrderByCreatedAtDesc(7L, "m1"))
                .thenReturn(List.of(row));

        List<MemoryHistoryEntry> history = service.getHistory(7L, "m1");

        assertThat(history).hasSize(1);
        assertThat(history.get(0).action()).isEqualTo(MemoryHistoryEntry.ACTION_ADD);
        assertThat(history.get(0).createdAt()).isNotNull();
        assertThat(history.get(0).undoable()).isTrue();
    }
}
