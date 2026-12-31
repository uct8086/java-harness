package uct8086.ai.memory.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uct8086.ai.core.config.HarnessProperties;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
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
import uct8086.ai.memory.merge.MemoryMergeAdvisor;
import uct8086.ai.memory.merge.MergeDecision;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.model.MemoryHistoryEntry;
import uct8086.ai.memory.persistence.MemoryEntity;
import uct8086.ai.memory.persistence.MemoryHistoryEntity;
import uct8086.ai.memory.persistence.MemoryHistoryMapper;
import uct8086.ai.memory.persistence.MemoryMapper;
import uct8086.ai.memory.support.MemorySanitizer;

class MemoryServiceSemanticDedupeTest {

    private MemoryMapper memoryMapper;
    private MemoryHistoryMapper historyMapper;
    private MemoryVectorService vectorService;
    private MemoryMergeAdvisor mergeAdvisor;
    private MemorySanitizer sanitizer;
    private HarnessProperties properties;
    private MemoryService service;

    @BeforeEach
    void setUp() {
        memoryMapper = mock(MemoryMapper.class);
        historyMapper = mock(MemoryHistoryMapper.class);
        vectorService = mock(MemoryVectorService.class);
        mergeAdvisor = mock(MemoryMergeAdvisor.class);
        sanitizer = new MemorySanitizer();
        properties = new HarnessProperties();
        ObjectMapper objectMapper = JsonMapper.builder().findAndAddModules().build();
        service = new MemoryService(memoryMapper, historyMapper, vectorService, mergeAdvisor,
                sanitizer, objectMapper, properties);
        when(memoryMapper.findActiveByUserIdAndContentHash(eq(7L), anyString())).thenReturn(List.of());
        when(memoryMapper.updateById(any(MemoryEntity.class))).thenReturn(1);
        when(memoryMapper.insert(any(MemoryEntity.class))).thenReturn(1);
    }

    private MemoryEntry entry(String id, Long userId, String category, String content, String kind,
                              int importance, boolean verified, String sourceType) {
        Instant now = Instant.now();
        return new MemoryEntry(
                id, category, content, now.minusSeconds(3600), now.minusSeconds(600),
                "user", String.valueOf(userId), kind, "active", sourceType, "s0",
                importance, verified, 0.5, null, sanitizer.hash(content),
                0, null, now.minusSeconds(3600), null, null);
    }

    private MemoryEntity entity(MemoryEntry entry) {
        MemoryEntity e = MemoryEntity.from(entry.scopeId().isBlank() ? 7L : Long.parseLong(entry.scopeId()), entry);
        e.setUserId(7L);
        return e;
    }

    private MemoryEntry incoming(String category, String content, String kind, int importance,
                                 boolean verified, String sourceType) {
        return new MemoryEntry(category, content, kind, sourceType, importance, "s2", verified);
    }

    @Test
    void skipsSemanticDedupeForEvalActorSummaryKindAndWhenDisabled() {
        MemoryEntry eval = incoming("general", "Eval fixture fact", "fact", 3, false, "user_stated");
        service.save(7L, eval, MemoryService.ACTOR_EVAL, null, "fixture");
        verify(vectorService, never()).findSimilar(anyLong(), anyString(), anyInt(), anyDouble());
        verify(memoryMapper).insert(any(MemoryEntity.class));

        MemoryEntry summary = incoming("profile", "用户档案：...", "summary", 5, false, "consolidator");
        service.save(7L, summary, "consolidator", null, "summary");
        verify(vectorService, never()).findSimilar(anyLong(), anyString(), anyInt(), anyDouble());

        properties.getMemory().setSemanticDedupeEnabled(false);
        MemoryEntry normal = incoming("preference", "Prefers Vim", "preference", 3, false, "user_stated");
        service.save(7L, normal, "user", null, "save");
        verify(vectorService, never()).findSimilar(anyLong(), anyString(), anyInt(), anyDouble());
        verify(mergeAdvisor, never()).decide(anyList(), any());
    }

    @Test
    void explicitIdUpdatePathSkipsSemanticDedupe() {
        MemoryEntry existing = entry("m1", 7L, "general", "Old content", "fact", 3, false, "user_stated");
        when(memoryMapper.selectById("m1")).thenReturn(entity(existing));

        MemoryEntry update = new MemoryEntry("m1", "general", "New content",
                existing.createdAt(), Instant.now());
        MemoryEntry saved = service.save(7L, update, "user", null, "edit");

        assertThat(saved.id()).isEqualTo("m1");
        verify(vectorService, never()).findSimilar(anyLong(), anyString(), anyInt(), anyDouble());
        verify(memoryMapper, never()).insert(any(MemoryEntity.class));
    }

    @Test
    void containmentMergeUpdatesExistingCandidateWithRicherContentAndMetadata() {
        MemoryEntry existing = entry("m1", 7L, "preference", "用户喜欢喝咖啡", "preference",
                2, false, "agent_inferred");
        existing = new MemoryEntry(existing.id(), existing.category(), existing.content(),
                existing.createdAt(), existing.updatedAt(), "user", "7", existing.kind(), "active",
                existing.sourceType(), existing.sourceRef(), existing.importance(), existing.verified(),
                0.4, null, existing.contentHash(), 0, null, existing.validFrom(), null, null);
        when(vectorService.findSimilar(eq(7L), eq("用户喜欢喝咖啡，每天一杯"), eq(5), eq(0.86)))
                .thenReturn(List.of(existing));

        MemoryEntry incoming = incoming("preference", "用户喜欢喝咖啡，每天一杯", "preference",
                4, true, "user_stated");
        MemoryEntry saved = service.save(7L, incoming, "user", "s2", "save");

        assertThat(saved.id()).isEqualTo("m1");
        assertThat(saved.content()).isEqualTo("用户喜欢喝咖啡，每天一杯");
        assertThat(saved.importance()).isEqualTo(4);
        assertThat(saved.verified()).isTrue();
        assertThat(saved.sourceType()).isEqualTo("user_stated");
        assertThat(saved.confidence()).isEqualTo(0.4);
        assertThat(saved.createdAt()).isEqualTo(existing.createdAt());
        verify(memoryMapper, never()).insert(any(MemoryEntity.class));
        ArgumentCaptor<MemoryEntity> captor = ArgumentCaptor.forClass(MemoryEntity.class);
        verify(memoryMapper).updateById(captor.capture());
        assertThat(captor.getValue().getId()).isEqualTo("m1");
        assertThat(captor.getValue().getContent()).isEqualTo("用户喜欢喝咖啡，每天一杯");
        ArgumentCaptor<MemoryHistoryEntity> historyCaptor = ArgumentCaptor.forClass(MemoryHistoryEntity.class);
        verify(historyMapper).insert(historyCaptor.capture());
        assertThat(historyCaptor.getValue().getAction()).isEqualTo(MemoryHistoryEntry.ACTION_UPDATE);
        assertThat(historyCaptor.getValue().getReason()).startsWith("semantic_dedupe_containment");
        verify(vectorService).index(eq(7L), eq(saved));
        verify(mergeAdvisor, never()).decide(anyList(), any());
    }

    @Test
    void reverseContainmentKeepsMoreCompleteExistingContent() {
        MemoryEntry existing = entry("m1", 7L, "preference", "用户喜欢喝美式咖啡且每天一杯",
                "preference", 3, false, "user_stated");
        when(vectorService.findSimilar(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenReturn(List.of(existing));

        MemoryEntry incoming = incoming("preference", "用户喜欢喝美式咖啡", "preference",
                4, false, "consolidator");
        MemoryEntry saved = service.save(7L, incoming, "user", null, "save");

        assertThat(saved.id()).isEqualTo("m1");
        assertThat(saved.content()).isEqualTo("用户喜欢喝美式咖啡且每天一杯");
        assertThat(saved.importance()).isEqualTo(4);
        verify(memoryMapper, never()).insert(any(MemoryEntity.class));
    }

    @Test
    void filtersCrossCategoryCrossUserSummaryAndSecretCandidates() {
        MemoryEntry otherCategory = entry("c1", 7L, "general", "用户喜欢喝咖啡", "fact", 3, false, "user_stated");
        MemoryEntry otherUser = entry("c2", 8L, "preference", "用户喜欢喝咖啡", "preference", 3, false, "user_stated");
        MemoryEntry summary = entry("c3", 7L, "profile", "用户档案：喜欢喝咖啡", "summary", 5, false, "consolidator");
        MemoryEntry secret = entry("c4", 7L, "preference", "用户喜欢喝咖啡 password=abc",
                "preference", 3, false, "user_stated");
        when(vectorService.findSimilar(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenReturn(List.of(otherCategory, otherUser, summary, secret));

        MemoryEntry incoming = incoming("preference", "用户喜欢喝咖啡", "preference", 3, false, "user_stated");
        MemoryEntry saved = service.save(7L, incoming, "user", null, "save");

        // No valid same-topic candidate -> normal insert, no advisor call.
        assertThat(saved.id()).isNotIn("c1", "c2", "c3", "c4");
        verify(memoryMapper).insert(any(MemoryEntity.class));
        verify(mergeAdvisor, never()).decide(anyList(), any());
    }

    @Test
    void profileCategoriesAreSameTopicWhenBothProfile() {
        properties.getMemory().setProfileCategories("profile,user_profile");
        MemoryEntry existing = entry("p1", 7L, "user_profile", "用户农历生日 1992 正月廿一",
                "fact", 3, false, "user_stated");
        when(vectorService.findSimilar(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenReturn(List.of(existing));

        MemoryEntry incoming = incoming("profile", "用户农历生日 1992 正月廿一", "fact",
                3, false, "consolidator");
        MemoryEntry saved = service.save(7L, incoming, "consolidator", null, "save");

        assertThat(saved.id()).isEqualTo("p1");
        verify(memoryMapper, never()).insert(any(MemoryEntity.class));
    }

    @Test
    void llmSkipMergesMetadataWithoutChangingContent() {
        MemoryEntry existing = entry("m1", 7L, "preference", "用户偏好中文回答", "preference",
                2, false, "agent_inferred");
        when(vectorService.findSimilar(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenReturn(List.of(existing));
        when(mergeAdvisor.decide(anyList(), any())).thenReturn(Optional.of(
                new MergeDecision("SKIP", "m1", null, null, null, null, "duplicate")));

        MemoryEntry incoming = incoming("preference", "用户偏好用中文回复", "preference",
                4, false, "user_stated");
        MemoryEntry saved = service.save(7L, incoming, "user", null, "save");

        assertThat(saved.id()).isEqualTo("m1");
        assertThat(saved.content()).isEqualTo("用户偏好中文回答");
        assertThat(saved.importance()).isEqualTo(4);
        assertThat(saved.sourceType()).isEqualTo("user_stated");
        verify(memoryMapper, never()).insert(any(MemoryEntity.class));
        ArgumentCaptor<MemoryHistoryEntity> historyCaptor = ArgumentCaptor.forClass(MemoryHistoryEntity.class);
        verify(historyMapper).insert(historyCaptor.capture());
        assertThat(historyCaptor.getValue().getReason()).startsWith("semantic_dedupe_skip");
    }

    @Test
    void llmUpdateUsesMergedContentAndDecisionMetadata() {
        MemoryEntry existing = entry("m1", 7L, "profile", "用户出生于壬申年", "fact", 2, false, "user_stated");
        when(vectorService.findSimilar(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenReturn(List.of(existing));
        when(mergeAdvisor.decide(anyList(), any())).thenReturn(Optional.of(
                new MergeDecision("UPDATE", "m1", "用户农历生日：1992年正月廿一（壬申年）",
                        "profile", "fact", 4, "补充农历生日")));

        MemoryEntry incoming = incoming("profile", "用户农历生日 1992 正月廿一", "fact",
                3, false, "consolidator");
        MemoryEntry saved = service.save(7L, incoming, "consolidator", null, "save");

        assertThat(saved.id()).isEqualTo("m1");
        assertThat(saved.content()).isEqualTo("用户农历生日：1992年正月廿一（壬申年）");
        assertThat(saved.importance()).isEqualTo(4);
        assertThat(saved.category()).isEqualTo("profile");
        verify(memoryMapper, never()).insert(any(MemoryEntity.class));
        ArgumentCaptor<MemoryHistoryEntity> historyCaptor = ArgumentCaptor.forClass(MemoryHistoryEntity.class);
        verify(historyMapper).insert(historyCaptor.capture());
        assertThat(historyCaptor.getValue().getReason()).startsWith("semantic_merge");
    }

    @Test
    void llmAddTimeoutExceptionInvalidTargetAndSecretMergedContentAllFallBackToInsert() {
        MemoryEntry existing = entry("m1", 7L, "preference", "用户偏好中文回答", "preference",
                3, false, "user_stated");
        when(vectorService.findSimilar(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenReturn(List.of(existing));

        // ADD decision
        when(mergeAdvisor.decide(anyList(), any())).thenReturn(Optional.of(
                new MergeDecision("ADD", null, null, null, null, null, "new")));
        MemoryEntry i1 = incoming("preference", "用户喜欢用中文交流", "preference", 3, false, "user_stated");
        assertThat(service.save(7L, i1, "user", null, "s1").id()).isNotEqualTo("m1");

        // Empty decision (timeout/invalid)
        when(mergeAdvisor.decide(anyList(), any())).thenReturn(Optional.empty());
        MemoryEntry i2 = incoming("preference", "用户喜欢用中文交流", "preference", 3, false, "user_stated");
        assertThat(service.save(7L, i2, "user", null, "s2").id()).isNotEqualTo("m1");

        // Advisor throws
        when(mergeAdvisor.decide(anyList(), any())).thenThrow(new RuntimeException("timeout"));
        MemoryEntry i3 = incoming("preference", "用户喜欢用中文交流", "preference", 3, false, "user_stated");
        assertThat(service.save(7L, i3, "user", null, "s3").id()).isNotEqualTo("m1");

        // Invalid targetId
        org.mockito.Mockito.reset(mergeAdvisor);
        when(mergeAdvisor.decide(anyList(), any())).thenReturn(Optional.of(
                new MergeDecision("UPDATE", "ghost", "merged", null, null, null, "bad")));
        MemoryEntry i4 = incoming("preference", "用户喜欢用中文交流", "preference", 3, false, "user_stated");
        assertThat(service.save(7L, i4, "user", null, "s4").id()).isNotEqualTo("m1");

        // Secret merged content rejected by sanitizer
        when(mergeAdvisor.decide(anyList(), any())).thenReturn(Optional.of(
                new MergeDecision("MERGE", "m1", "password=supersecret", null, null, null, "secret")));
        MemoryEntry i5 = incoming("preference", "用户喜欢用中文交流", "preference", 3, false, "user_stated");
        assertThat(service.save(7L, i5, "user", null, "s5").id()).isNotEqualTo("m1");

        verify(memoryMapper, org.mockito.Mockito.times(5)).insert(any(MemoryEntity.class));
        verify(memoryMapper, never()).updateById(any(MemoryEntity.class));
    }

    @Test
    void vectorRecallFailureDegradesToNormalInsert() {
        when(vectorService.findSimilar(anyLong(), anyString(), anyInt(), anyDouble()))
                .thenThrow(new RuntimeException("pgvector down"));

        MemoryEntry incoming = incoming("preference", "用户偏好中文回答", "preference",
                3, false, "user_stated");
        MemoryEntry saved = service.save(7L, incoming, "user", null, "save");

        assertThat(saved.id()).isNotBlank();
        verify(memoryMapper).insert(any(MemoryEntity.class));
        verify(mergeAdvisor, never()).decide(anyList(), any());
    }
}
