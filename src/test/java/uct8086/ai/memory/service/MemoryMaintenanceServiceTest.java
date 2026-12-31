package uct8086.ai.memory.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uct8086.ai.auth.entity.UserEntity;
import uct8086.ai.auth.mapper.UserMapper;
import uct8086.ai.core.config.HarnessProperties;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.memory.merge.MemoryMergeAdvisor;
import uct8086.ai.memory.merge.MergeDecision;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.persistence.MemoryEntity;
import uct8086.ai.memory.persistence.MemoryMapper;
import uct8086.ai.memory.support.MemorySanitizer;

class MemoryMaintenanceServiceTest {

    private UserMapper userMapper;
    private MemoryMapper memoryMapper;
    private MemoryService memoryService;
    private MemoryVectorService memoryVectorService;
    private MemoryMergeAdvisor mergeAdvisor;
    private MemoryProfileService profileService;
    private MemorySanitizer sanitizer;
    private HarnessProperties properties;
    private MemoryMaintenanceService service;

    @BeforeEach
    void setUp() {
        userMapper = mock(UserMapper.class);
        memoryMapper = mock(MemoryMapper.class);
        memoryService = mock(MemoryService.class);
        memoryVectorService = mock(MemoryVectorService.class);
        mergeAdvisor = mock(MemoryMergeAdvisor.class);
        profileService = mock(MemoryProfileService.class);
        sanitizer = new MemorySanitizer();
        properties = new HarnessProperties();
        service = new MemoryMaintenanceService(userMapper, memoryMapper, memoryService,
                sanitizer, properties, memoryVectorService, mergeAdvisor, profileService);
    }

    private MemoryEntity entity(String id, String content, String hash, int importance,
                                boolean verified, LocalDateTime createdAt) {
        MemoryEntry base = new MemoryEntry("general", content, "fact",
                "user_stated", importance, null, verified);
        MemoryEntity e = MemoryEntity.from(7L, base);
        e.setId(id);
        e.setContentHash(hash);
        e.setCreatedAt(createdAt);
        e.setUpdatedAt(createdAt);
        return e;
    }

    @Test
    void maintainUserMergesDuplicatesKeepingVerifiedBestKeeper() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity unverifiedEarly = entity("e1", "Prefers Java", "hash-java", 3, false, t);
        MemoryEntity verifiedLater = entity("e2", "Prefers Java", "hash-java", 2, true, t.plusHours(1));
        MemoryEntity unique = entity("e3", "Uses Maven", "hash-maven", 4, false, t);
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L))
                .thenReturn(List.of(unverifiedEarly, verifiedLater, unique));
        when(memoryService.mergeDuplicate(eq(7L), eq("e2"), eq("e1"), eq("maintenance"), anyString()))
                .thenReturn(true);

        int merged = service.maintainUser(7L);

        assertThat(merged).isEqualTo(1);
        verify(memoryService).mergeDuplicate(eq(7L), eq("e2"), eq("e1"), eq("maintenance"), anyString());
        verify(memoryService, never()).mergeDuplicate(eq(7L), eq("e3"), eq("e1"), anyString(), anyString());
    }

    @Test
    void maintainUserComputesMissingContentHash() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity a = entity("a", "Same content", null, 3, false, t);
        MemoryEntity b = entity("b", "Same content", null, 3, false, t.plusMinutes(1));
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(a, b));
        when(memoryService.mergeDuplicate(eq(7L), eq("a"), eq("b"), eq("maintenance"), anyString()))
                .thenReturn(true);

        int merged = service.maintainUser(7L);

        assertThat(merged).isEqualTo(1);
        verify(memoryService).mergeDuplicate(eq(7L), eq("a"), eq("b"), eq("maintenance"), anyString());
    }

    @Test
    void maintainUserSkipsWhenDisabled() {
        properties.getMemory().setMaintenanceEnabled(false);

        assertThat(service.maintainUser(7L)).isZero();

        verifyNoInteractions(memoryMapper, memoryService);
    }

    @Test
    void maintainAllUsersWalksEnabledUsersAndIsolatesFailures() {
        UserEntity enabledUser = new UserEntity();
        enabledUser.setId(7L);
        enabledUser.setUsername("alice");
        enabledUser.setEnabled(true);
        UserEntity disabledUser = new UserEntity();
        disabledUser.setId(8L);
        disabledUser.setUsername("bob");
        disabledUser.setEnabled(false);
        when(userMapper.selectList(null)).thenReturn(List.of(enabledUser, disabledUser));
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of());

        service.maintainAllUsers();

        verify(memoryMapper).findByUserIdOrderByCreatedAtAsc(7L);
        verify(memoryMapper, never()).findByUserIdOrderByCreatedAtAsc(8L);
    }

    private MemoryEntity semanticEntity(String id, String content, int importance,
                                        boolean verified, LocalDateTime createdAt) {
        return semanticEntity(id, "preference", content, importance, verified, createdAt);
    }

    private MemoryEntity semanticEntity(String id, String category, String content, int importance,
                                        boolean verified, LocalDateTime createdAt) {
        MemoryEntry base = new MemoryEntry(category, content, "preference",
                "user_stated", importance, null, verified);
        MemoryEntity e = MemoryEntity.from(7L, base);
        e.setId(id);
        e.setContentHash(sanitizer.hash(content));
        e.setCreatedAt(createdAt);
        e.setUpdatedAt(createdAt);
        return e;
    }

    @Test
    void semanticMaintenanceMergesContainmentIntoBestKeeperAndUpdatesContent() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity e1 = semanticEntity("e1", "用户喜欢喝咖啡", 3, true, t);
        MemoryEntity e2 = semanticEntity("e2", "用户喜欢喝咖啡，每天一杯", 3, false, t.plusHours(1));
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(e1, e2));
        when(memoryService.listActive(7L)).thenReturn(List.of(e1.toEntry(), e2.toEntry()));
        when(memoryVectorService.findSimilar(eq(7L), eq("用户喜欢喝咖啡"), anyInt(), anyDouble()))
                .thenReturn(List.of(e2.toEntry()));
        when(memoryService.update(eq(7L), any(MemoryEntry.class), eq("maintenance"), any(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        when(memoryService.mergeDuplicate(eq(7L), eq("e1"), eq("e2"), eq("maintenance"), anyString()))
                .thenReturn(true);
        when(profileService.synthesizeProfileSummaryOutcome(eq(7L), eq("maintenance"), any()))
                .thenReturn(MemoryProfileService.ProfileSynthesisOutcome.empty());

        MemoryMaintenanceService.MaintenanceStats stats = service.maintainUserDetailed(7L);

        assertThat(stats.exactMerged()).isZero();
        assertThat(stats.semanticMerged()).isEqualTo(1);
        assertThat(stats.totalMerged()).isEqualTo(1);
        verify(memoryService).update(eq(7L), any(MemoryEntry.class), eq("maintenance"), any(),
                org.mockito.ArgumentMatchers.contains("semantic maintenance"));
        verify(memoryService).mergeDuplicate(eq(7L), eq("e1"), eq("e2"), eq("maintenance"), anyString());
    }

    @Test
    void semanticMaintenanceUsesLlmAdvisorForNonContainmentSimilarCandidates() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity e1 = semanticEntity("e1", "用户偏好中文回答", 3, true, t);
        MemoryEntity e2 = semanticEntity("e2", "用户喜欢用中文交流", 3, false, t.plusHours(1));
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(e1, e2));
        when(memoryService.listActive(7L)).thenReturn(List.of(e1.toEntry(), e2.toEntry()));
        when(memoryVectorService.findSimilar(eq(7L), eq("用户偏好中文回答"), anyInt(), anyDouble()))
                .thenReturn(List.of(e2.toEntry()));
        when(mergeAdvisor.decide(anyList(), any())).thenReturn(Optional.of(
                new MergeDecision("MERGE", "e2", "用户偏好用中文交流", "preference",
                        "preference", 4, "语义合并")));
        when(memoryService.update(eq(7L), any(MemoryEntry.class), eq("maintenance"), any(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        when(memoryService.mergeDuplicate(eq(7L), eq("e1"), eq("e2"), eq("maintenance"), anyString()))
                .thenReturn(true);
        when(profileService.synthesizeProfileSummaryOutcome(eq(7L), eq("maintenance"), any()))
                .thenReturn(MemoryProfileService.ProfileSynthesisOutcome.empty());

        MemoryMaintenanceService.MaintenanceStats stats = service.maintainUserDetailed(7L);

        assertThat(stats.semanticMerged()).isEqualTo(1);
        ArgumentCaptor<MemoryEntry> captor = ArgumentCaptor.forClass(MemoryEntry.class);
        verify(memoryService).update(eq(7L), captor.capture(), eq("maintenance"), any(), anyString());
        assertThat(captor.getValue().id()).isEqualTo("e1");
        assertThat(captor.getValue().content()).isEqualTo("用户偏好用中文交流");
        assertThat(captor.getValue().importance()).isEqualTo(4);
    }

    @Test
    void semanticMaintenanceSkipsSummariesRespectsSwitchesAndIsolatesFailures() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntry summaryBase = new MemoryEntry("profile", "用户档案：姓名：张三", "summary",
                "consolidator", 5, null, true);
        MemoryEntity summary = MemoryEntity.from(7L, summaryBase);
        summary.setId("sum1");
        summary.setContentHash(sanitizer.hash(summaryBase.content()));
        summary.setCreatedAt(t);
        summary.setUpdatedAt(t);
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(summary));
        when(memoryService.listActive(7L)).thenReturn(List.of(summary.toEntry()));
        when(profileService.synthesizeProfileSummaryOutcome(eq(7L), eq("maintenance"), any()))
                .thenReturn(MemoryProfileService.ProfileSynthesisOutcome.empty());

        service.maintainUser(7L);
        verify(memoryVectorService, never()).findSimilar(any(), any(), anyInt(), anyDouble());

        MemoryEntity e1 = semanticEntity("e1", "用户偏好中文回答", 3, true, t);
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(e1));
        when(memoryService.listActive(7L)).thenReturn(List.of(e1.toEntry()));
        when(memoryVectorService.findSimilar(eq(7L), eq("用户偏好中文回答"), anyInt(), anyDouble()))
                .thenThrow(new RuntimeException("vector down"));

        service.maintainUser(7L);
        verify(memoryService, never()).mergeDuplicate(any(), anyString(), anyString(), anyString(), anyString());

        properties.getMemory().setMaintenanceSemanticEnabled(false);
        service.maintainUser(7L);
        verify(memoryVectorService, times(1)).findSimilar(eq(7L), anyString(), anyInt(), anyDouble());
    }

    @Test
    void profileSynthesisRunsAfterSemanticPhaseAndStatsMapContainsAllKeys() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity e1 = semanticEntity("e1", "only one", 3, false, t);
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(e1));
        when(memoryService.listActive(7L)).thenReturn(List.of(e1.toEntry()));
        when(profileService.synthesizeProfileSummaryOutcome(eq(7L), eq("maintenance"), any()))
                .thenReturn(new MemoryProfileService.ProfileSynthesisOutcome(
                        new MemoryProfileService.ProfileSynthesisResult(true, 2, 0, 3),
                        "sum1", List.of("f1", "f2"), 0));

        MemoryMaintenanceService.MaintenanceStats stats = service.maintainUserDetailed(7L);

        assertThat(stats.profileSummaryUpdated()).isEqualTo(1);
        assertThat(stats.profileFactsMerged()).isEqualTo(2);
        assertThat(stats.activeBefore()).isEqualTo(1);
        assertThat(stats.totalMerged()).isEqualTo(2);
        assertThat(stats.toMap())
                .containsKeys("exactMerged", "semanticMerged", "profileSummaryUpdated",
                        "profileFactsMerged", "activeBefore", "activeAfter", "mergedTotal")
                .containsEntry("profileSummaryUpdated", 1)
                .containsEntry("profileFactsMerged", 2);
        assertThat(service.maintainUser(7L)).isEqualTo(2);
        verify(profileService, times(2))
                .synthesizeProfileSummaryOutcome(eq(7L), eq("maintenance"), any());
    }

    @Test
    void profileSynthesisSwitchOffSkipsSynthesis() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity e1 = semanticEntity("e1", "only one", 3, false, t);
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(e1));
        when(memoryService.listActive(7L)).thenReturn(List.of(e1.toEntry()));
        properties.getMemory().setProfileSummaryEnabled(false);

        service.maintainUser(7L);

        verify(profileService, never()).synthesizeProfileSummaryOutcome(any(), anyString(), any());
    }

    @Test
    void crossCategorySemanticMergeUsesAdvisorAndReportsMergePair() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity e1 = semanticEntity("e1", "preference", "用户偏好使用中文交流", 3, true, t);
        MemoryEntity e2 = semanticEntity("e2", "general", "用户偏好使用中文进行沟通", 3, false, t.plusHours(1));
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(e1, e2));
        when(memoryService.listActive(7L)).thenReturn(List.of(e1.toEntry(), e2.toEntry()));
        when(memoryVectorService.findSimilar(eq(7L), eq("用户偏好使用中文交流"), anyInt(), anyDouble()))
                .thenReturn(List.of(e2.toEntry()));
        when(mergeAdvisor.decide(anyList(), any())).thenReturn(Optional.of(
                new MergeDecision("MERGE", "e2", "用户偏好使用中文交流与沟通", "preference",
                        "preference", 4, "跨类别语义合并")));
        when(memoryService.update(eq(7L), any(MemoryEntry.class), eq("maintenance"), any(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        when(memoryService.mergeDuplicate(eq(7L), eq("e1"), eq("e2"), eq("maintenance"), anyString()))
                .thenReturn(true);
        when(profileService.synthesizeProfileSummaryOutcome(eq(7L), eq("maintenance"), any()))
                .thenReturn(MemoryProfileService.ProfileSynthesisOutcome.empty());

        MemoryMaintenanceService.MaintenanceStats stats = service.maintainUserDetailed(7L);

        assertThat(stats.semanticMerged()).isEqualTo(1);
        assertThat(stats.mergesTotal()).isEqualTo(1);
        assertThat(stats.merges()).hasSize(1);
        MemoryMaintenanceService.MergePair pair = stats.merges().get(0);
        assertThat(pair.keeperId()).isEqualTo("e1");
        assertThat(pair.duplicateId()).isEqualTo("e2");
        assertThat(pair.action()).isEqualTo("MERGE");
        assertThat(pair.reason()).contains("跨类别语义合并");
        ArgumentCaptor<MemoryEntry> captor = ArgumentCaptor.forClass(MemoryEntry.class);
        verify(memoryService).update(eq(7L), captor.capture(), eq("maintenance"), any(), anyString());
        assertThat(captor.getValue().category()).isEqualTo("preference");
        assertThat(captor.getValue().content()).isEqualTo("用户偏好使用中文交流与沟通");
        assertThat(captor.getValue().importance()).isEqualTo(4);
        assertThat(stats.toMap()).containsEntry("mergesTotal", 1)
                .containsKey("merges");
    }

    @Test
    void dryRunReportsExactSemanticAndProfileCandidatesWithoutAnyWrite() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity x1 = entity("x1", "Prefers Java", sanitizer.hash("Prefers Java"), 3, true, t);
        MemoryEntity x2 = entity("x2", "Prefers Java", sanitizer.hash("Prefers Java"), 2, false, t.plusMinutes(1));
        MemoryEntity s1 = semanticEntity("s1", "preference", "用户偏好使用中文交流", 3, true, t);
        MemoryEntity s2 = semanticEntity("s2", "general", "用户偏好使用中文进行沟通", 3, false, t.plusHours(1));
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(x1, x2, s1, s2));
        when(memoryService.listActive(7L))
                .thenReturn(List.of(x1.toEntry(), x2.toEntry(), s1.toEntry(), s2.toEntry()));
        when(memoryVectorService.findSimilar(eq(7L), eq("用户偏好使用中文交流"), anyInt(), anyDouble()))
                .thenReturn(List.of(s2.toEntry()));
        when(mergeAdvisor.decide(anyList(), any())).thenReturn(Optional.of(
                new MergeDecision("UPDATE", "s2", "用户偏好使用中文交流与沟通", "preference",
                        "preference", 4, "dry run 合并决策")));
        when(profileService.previewSynthesis(7L)).thenReturn(
                new MemoryProfileService.ProfileSynthesisPreview("用户档案：所在地：上海", 5,
                        List.of("p1"), "预览档案"));

        MemoryMaintenanceService.MaintenanceStats stats = service.maintainUserDetailed(7L, true, null);

        assertThat(stats.dryRun()).isTrue();
        assertThat(stats.exactMerged()).isEqualTo(1);
        assertThat(stats.semanticMerged()).isEqualTo(1);
        assertThat(stats.profileSummaryUpdated()).isEqualTo(1);
        assertThat(stats.profileFactsMerged()).isEqualTo(1);
        assertThat(stats.activeBefore()).isEqualTo(4);
        assertThat(stats.activeAfter()).isEqualTo(4);
        assertThat(stats.merges()).extracting(MemoryMaintenanceService.MergePair::action)
                .containsExactly("exact", "UPDATE");
        assertThat(stats.merges().get(0).keeperId()).isEqualTo("x1");
        assertThat(stats.merges().get(0).duplicateId()).isEqualTo("x2");
        assertThat(stats.merges().get(1).keeperId()).isEqualTo("s1");
        assertThat(stats.merges().get(1).duplicateId()).isEqualTo("s2");
        assertThat(stats.merges().get(0).reason()).contains("dry-run");
        assertThat(stats.merges().get(1).reason()).contains("dry-run");
        assertThat(stats.profilePreview()).isNotNull();
        assertThat(stats.profilePreview().content()).isEqualTo("用户档案：所在地：上海");
        assertThat(stats.toMap()).containsEntry("dryRun", true)
                .containsKey("profilePreview");

        verify(memoryService, never()).update(any(), any(), anyString(), any(), anyString());
        verify(memoryService, never()).mergeDuplicate(any(), anyString(), anyString(), anyString(), anyString());
        verify(memoryService, never()).save(any(), any(), anyString(), any(), anyString());
        verify(profileService, never()).synthesizeProfileSummaryOutcome(any(), anyString(), any());
    }

    @Test
    void maxMergesLimitStopsRunAndReportsHasMoreRemainingCandidates() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity e1 = semanticEntity("e1", "preference", "用户喜欢喝咖啡", 3, true, t);
        MemoryEntity e2 = semanticEntity("e2", "general", "用户喜欢喝咖啡，每天一杯", 3, false, t.plusMinutes(1));
        MemoryEntity e3 = semanticEntity("e3", "preference", "用户偏好中文交流", 3, true, t);
        MemoryEntity e4 = semanticEntity("e4", "general", "用户偏好中文交流，简洁", 3, false, t.plusMinutes(2));
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(e1, e2, e3, e4));
        when(memoryService.listActive(7L))
                .thenReturn(List.of(e1.toEntry(), e2.toEntry(), e3.toEntry(), e4.toEntry()));
        when(memoryVectorService.findSimilar(eq(7L), eq("用户喜欢喝咖啡"), anyInt(), anyDouble()))
                .thenReturn(List.of(e2.toEntry()));
        when(memoryVectorService.findSimilar(eq(7L), eq("用户偏好中文交流"), anyInt(), anyDouble()))
                .thenReturn(List.of(e4.toEntry()));
        when(memoryService.update(eq(7L), any(MemoryEntry.class), eq("maintenance"), any(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        when(memoryService.mergeDuplicate(eq(7L), anyString(), anyString(), eq("maintenance"), anyString()))
                .thenReturn(true);
        when(profileService.synthesizeProfileSummaryOutcome(eq(7L), eq("maintenance"), any()))
                .thenReturn(MemoryProfileService.ProfileSynthesisOutcome.empty());

        MemoryMaintenanceService.MaintenanceStats stats = service.maintainUserDetailed(7L, false, 1);

        assertThat(stats.maxMerges()).isEqualTo(1);
        assertThat(stats.semanticMerged()).isEqualTo(1);
        assertThat(stats.hasMore()).isTrue();
        assertThat(stats.remainingMergeable()).isEqualTo(1);
        assertThat(stats.merges()).hasSize(1);
        assertThat(stats.merges().get(0).keeperId()).isEqualTo("e1");
        assertThat(stats.merges().get(0).duplicateId()).isEqualTo("e2");
        verify(memoryService).mergeDuplicate(eq(7L), eq("e1"), eq("e2"), eq("maintenance"), anyString());
        verify(memoryService, never()).mergeDuplicate(eq(7L), eq("e3"), eq("e4"), eq("maintenance"), anyString());
        assertThat(stats.toMap()).containsEntry("hasMore", true)
                .containsEntry("remainingMergeable", 1)
                .containsEntry("maxMerges", 1);
    }

    @Test
    void invalidMaxMergesIsRejected() {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> service.maintainUserDetailed(7L, false, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxMerges");
    }

    @Test
    void profileCategoryFactsAreLeftToProfileAggregationInSemanticPhase() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity p1 = semanticEntity("p1", "profile", "用户农历生日 1992 正月廿一", 3, false, t);
        MemoryEntity p2 = semanticEntity("p2", "profile", "用户出生于农历正月廿一", 3, false, t.plusMinutes(1));
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(p1, p2));
        when(memoryService.listActive(7L)).thenReturn(List.of(p1.toEntry(), p2.toEntry()));
        when(profileService.synthesizeProfileSummaryOutcome(eq(7L), eq("maintenance"), any()))
                .thenReturn(new MemoryProfileService.ProfileSynthesisOutcome(
                        new MemoryProfileService.ProfileSynthesisResult(true, 2, 0, 3),
                        "sum1", List.of("p1", "p2"), 0));

        MemoryMaintenanceService.MaintenanceStats stats = service.maintainUserDetailed(7L);

        assertThat(stats.semanticMerged()).isZero();
        assertThat(stats.profileFactsMerged()).isEqualTo(2);
        verify(memoryVectorService, never()).findSimilar(any(), any(), anyInt(), anyDouble());
        verify(memoryService, never()).mergeDuplicate(any(), anyString(), anyString(), eq("maintenance"), anyString());
        assertThat(stats.merges()).extracting(MemoryMaintenanceService.MergePair::action)
                .containsExactly("profile-merge", "profile-merge");
    }

    @Test
    void reindexMissingVectorsRunsAtStartWhenEnabledAndSkippedOnDryRunOrDisabled() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity e1 = semanticEntity("e1", "preference", "only one", 3, false, t);
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(e1));
        when(memoryService.listActive(7L)).thenReturn(List.of(e1.toEntry()));
        when(memoryVectorService.reindexMissingVectors(7L)).thenReturn(3);
        when(profileService.synthesizeProfileSummaryOutcome(eq(7L), eq("maintenance"), any()))
                .thenReturn(MemoryProfileService.ProfileSynthesisOutcome.empty());

        MemoryMaintenanceService.MaintenanceStats stats = service.maintainUserDetailed(7L);

        assertThat(stats.vectorsReindexed()).isEqualTo(3);
        assertThat(stats.toMap()).containsEntry("vectorsReindexed", 3);
        verify(memoryVectorService).reindexMissingVectors(7L);

        // dryRun never writes vectors.
        org.mockito.Mockito.reset(memoryVectorService);
        when(memoryVectorService.findSimilar(any(), anyString(), anyInt(), anyDouble()))
                .thenReturn(List.of());
        service.maintainUserDetailed(7L, true, null);
        verify(memoryVectorService, never()).reindexMissingVectors(org.mockito.ArgumentMatchers.anyLong());

        // Switch off skips backfill on real runs.
        properties.getMemory().setMaintenanceReindexVectorsEnabled(false);
        service.maintainUserDetailed(7L);
        verify(memoryVectorService, never()).reindexMissingVectors(org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void lexicalCandidatesMergeChineseNearSynonymPreferencesAcrossCategories() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity e1 = semanticEntity("e1", "preference", "用户偏好使用中文交流。", 3, true, t);
        MemoryEntity e2 = semanticEntity("e2", "communication_preference",
                "用户使用中文沟通", 3, false, t.plusHours(1));
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(e1, e2));
        when(memoryService.listActive(7L)).thenReturn(List.of(e1.toEntry(), e2.toEntry()));
        when(memoryVectorService.findSimilar(any(), anyString(), anyInt(), anyDouble()))
                .thenReturn(List.of());
        when(mergeAdvisor.decide(anyList(), any())).thenReturn(Optional.of(
                new MergeDecision("MERGE", "e2", "用户偏好使用中文交流与沟通", "preference",
                        "fact", 4, "中文近义偏好合并")));
        when(memoryService.update(eq(7L), any(MemoryEntry.class), eq("maintenance"), any(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        when(memoryService.mergeDuplicate(eq(7L), eq("e1"), eq("e2"), eq("maintenance"), anyString()))
                .thenReturn(true);
        when(profileService.synthesizeProfileSummaryOutcome(eq(7L), eq("maintenance"), any()))
                .thenReturn(MemoryProfileService.ProfileSynthesisOutcome.empty());

        MemoryMaintenanceService.MaintenanceStats stats = service.maintainUserDetailed(7L);

        assertThat(stats.semanticMerged()).isEqualTo(1);
        assertThat(stats.merges()).hasSize(1);
        MemoryMaintenanceService.MergePair pair = stats.merges().get(0);
        assertThat(pair.keeperId()).isEqualTo("e1");
        assertThat(pair.duplicateId()).isEqualTo("e2");
        assertThat(pair.action()).isEqualTo("MERGE");
        assertThat(pair.reason()).contains("中文近义偏好合并");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MemoryEntry>> candidatesCaptor = ArgumentCaptor.forClass(List.class);
        verify(mergeAdvisor).decide(candidatesCaptor.capture(), any());
        assertThat(candidatesCaptor.getValue()).extracting(MemoryEntry::id).containsExactly("e2");
        ArgumentCaptor<MemoryEntry> updateCaptor = ArgumentCaptor.forClass(MemoryEntry.class);
        verify(memoryService).update(eq(7L), updateCaptor.capture(), eq("maintenance"), any(), anyString());
        assertThat(updateCaptor.getValue().content()).isEqualTo("用户偏好使用中文交流与沟通");
        assertThat(updateCaptor.getValue().category()).isEqualTo("preference");
        assertThat(updateCaptor.getValue().importance()).isEqualTo(4);
        verify(memoryService).mergeDuplicate(eq(7L), eq("e1"), eq("e2"), eq("maintenance"), anyString());
    }

    @Test
    void lexicalCandidatesMergeOahProjectDuplicates() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity e1 = semanticEntity("e1", "project", "OAH 项目：智能体协作平台", 4, true, t);
        MemoryEntity e2 = semanticEntity("e2", "project", "OAH项目 支持多智能体协作平台", 3, false, t.plusHours(1));
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(e1, e2));
        when(memoryService.listActive(7L)).thenReturn(List.of(e1.toEntry(), e2.toEntry()));
        when(memoryVectorService.findSimilar(any(), anyString(), anyInt(), anyDouble()))
                .thenReturn(List.of());
        when(mergeAdvisor.decide(anyList(), any())).thenReturn(Optional.of(
                new MergeDecision("UPDATE", "e2", "OAH 项目：智能体协作平台（支持多智能体协作）",
                        "project", "fact", 4, "OAH 项目描述重复")));
        when(memoryService.update(eq(7L), any(MemoryEntry.class), eq("maintenance"), any(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        when(memoryService.mergeDuplicate(eq(7L), eq("e1"), eq("e2"), eq("maintenance"), anyString()))
                .thenReturn(true);
        when(profileService.synthesizeProfileSummaryOutcome(eq(7L), eq("maintenance"), any()))
                .thenReturn(MemoryProfileService.ProfileSynthesisOutcome.empty());

        MemoryMaintenanceService.MaintenanceStats stats = service.maintainUserDetailed(7L);

        assertThat(stats.semanticMerged()).isEqualTo(1);
        assertThat(stats.merges()).extracting(MemoryMaintenanceService.MergePair::keeperId)
                .containsExactly("e1");
        assertThat(stats.merges()).extracting(MemoryMaintenanceService.MergePair::duplicateId)
                .containsExactly("e2");
        assertThat(stats.merges().get(0).action()).isEqualTo("UPDATE");
        verify(memoryService).mergeDuplicate(eq(7L), eq("e1"), eq("e2"), eq("maintenance"), anyString());
    }

    @Test
    void vectorAndLexicalCandidatesAreDeduplicatedBeforeAdvisor() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity e1 = semanticEntity("e1", "preference", "用户偏好使用中文交流", 3, true, t);
        MemoryEntity e2 = semanticEntity("e2", "preference", "用户偏好使用中文进行沟通", 3, false, t.plusHours(1));
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(e1, e2));
        when(memoryService.listActive(7L)).thenReturn(List.of(e1.toEntry(), e2.toEntry()));
        when(memoryVectorService.findSimilar(eq(7L), eq("用户偏好使用中文交流"), anyInt(), anyDouble()))
                .thenReturn(List.of(e2.toEntry()));
        when(mergeAdvisor.decide(anyList(), any())).thenReturn(Optional.of(
                new MergeDecision("MERGE", "e2", "用户偏好使用中文交流与沟通", "preference",
                        "fact", 4, "合并")));
        when(memoryService.update(eq(7L), any(MemoryEntry.class), eq("maintenance"), any(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        when(memoryService.mergeDuplicate(eq(7L), eq("e1"), eq("e2"), eq("maintenance"), anyString()))
                .thenReturn(true);
        when(profileService.synthesizeProfileSummaryOutcome(eq(7L), eq("maintenance"), any()))
                .thenReturn(MemoryProfileService.ProfileSynthesisOutcome.empty());

        MemoryMaintenanceService.MaintenanceStats stats = service.maintainUserDetailed(7L);

        assertThat(stats.semanticMerged()).isEqualTo(1);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MemoryEntry>> candidatesCaptor = ArgumentCaptor.forClass(List.class);
        verify(mergeAdvisor, times(1)).decide(candidatesCaptor.capture(), any());
        assertThat(candidatesCaptor.getValue()).extracting(MemoryEntry::id).containsExactly("e2");
        verify(memoryService, times(1)).mergeDuplicate(eq(7L), eq("e1"), eq("e2"),
                eq("maintenance"), anyString());
    }

    @Test
    void dryRunLexicalCandidateDecisionIsReportedWithoutAnyWrite() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity e1 = semanticEntity("e1", "preference", "用户偏好使用中文交流。", 3, true, t);
        MemoryEntity e2 = semanticEntity("e2", "communication_preference", "用户使用中文沟通", 3, false, t.plusHours(1));
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(e1, e2));
        when(memoryService.listActive(7L)).thenReturn(List.of(e1.toEntry(), e2.toEntry()));
        when(memoryVectorService.findSimilar(any(), anyString(), anyInt(), anyDouble()))
                .thenReturn(List.of());
        when(mergeAdvisor.decide(anyList(), any())).thenReturn(Optional.of(
                new MergeDecision("MERGE", "e2", "用户偏好使用中文交流沟通", "preference",
                        "fact", 4, "dry-run 词面候选")));

        MemoryMaintenanceService.MaintenanceStats stats = service.maintainUserDetailed(7L, true, null);

        assertThat(stats.dryRun()).isTrue();
        assertThat(stats.semanticMerged()).isEqualTo(1);
        assertThat(stats.merges()).hasSize(1);
        assertThat(stats.merges().get(0).keeperId()).isEqualTo("e1");
        assertThat(stats.merges().get(0).duplicateId()).isEqualTo("e2");
        assertThat(stats.merges().get(0).action()).isEqualTo("MERGE");
        assertThat(stats.merges().get(0).reason()).startsWith("dry-run:");
        verify(memoryService, never()).update(any(), any(), anyString(), any(), anyString());
        verify(memoryService, never()).mergeDuplicate(any(), anyString(), anyString(), anyString(), anyString());
        verify(memoryVectorService, never()).reindexMissingVectors(org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void maxMergesLimitRemainingEstimateIncludesLexicalCandidatePairs() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity e1 = semanticEntity("e1", "preference", "用户喜欢喝咖啡", 3, true, t);
        MemoryEntity e2 = semanticEntity("e2", "general", "用户喜欢喝咖啡，每天一杯", 3, false, t.plusMinutes(1));
        MemoryEntity e3 = semanticEntity("e3", "preference", "用户偏好中文交流", 3, true, t);
        MemoryEntity e4 = semanticEntity("e4", "general", "用户偏好中文交流，简洁", 3, false, t.plusMinutes(2));
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(e1, e2, e3, e4));
        when(memoryService.listActive(7L))
                .thenReturn(List.of(e1.toEntry(), e2.toEntry(), e3.toEntry(), e4.toEntry()));
        when(memoryVectorService.findSimilar(any(), anyString(), anyInt(), anyDouble()))
                .thenReturn(List.of());
        when(memoryService.update(eq(7L), any(MemoryEntry.class), eq("maintenance"), any(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        when(memoryService.mergeDuplicate(eq(7L), anyString(), anyString(), eq("maintenance"), anyString()))
                .thenReturn(true);
        when(profileService.synthesizeProfileSummaryOutcome(eq(7L), eq("maintenance"), any()))
                .thenReturn(MemoryProfileService.ProfileSynthesisOutcome.empty());

        MemoryMaintenanceService.MaintenanceStats stats = service.maintainUserDetailed(7L, false, 1);

        assertThat(stats.semanticMerged()).isEqualTo(1);
        assertThat(stats.hasMore()).isTrue();
        assertThat(stats.remainingMergeable()).isEqualTo(1);
        assertThat(stats.merges()).hasSize(1);
        assertThat(stats.merges().get(0).keeperId()).isEqualTo("e1");
        assertThat(stats.merges().get(0).duplicateId()).isEqualTo("e2");
        verify(memoryService).mergeDuplicate(eq(7L), eq("e1"), eq("e2"), eq("maintenance"), anyString());
        verify(memoryService, never()).mergeDuplicate(eq(7L), eq("e3"), eq("e4"), eq("maintenance"), anyString());
    }
}
