package uct8086.ai.core.context;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SessionSummaryServiceTest {

    private uct8086.ai.persistence.SessionSummaryMapper mapper;
    private SessionSummaryService service;

    @BeforeEach
    void setUp() {
        mapper = mock(uct8086.ai.persistence.SessionSummaryMapper.class);
        service = new SessionSummaryService(mapper);
    }

    private static uct8086.ai.persistence.SessionSummaryEntity entity(int version, long upTo) {
        uct8086.ai.persistence.SessionSummaryEntity e = new uct8086.ai.persistence.SessionSummaryEntity();
        e.setId(10L + version);
        e.setUserId(7L);
        e.setSessionId("s1");
        e.setVersion(version);
        e.setUpToMessageId(upTo);
        e.setSummaryText("Goal: g");
        e.setSummaryJson("{\"goal\":\"g\",\"pinnedFacts\":[\"x\"]}");
        e.setPinnedFactsJson("[\"x\"]");
        e.setTokenCount(5);
        e.setSourceMessageCount(2);
        e.setModel("deepseek-flash");
        e.setPromptVersion("v1");
        e.setDurationMs(12L);
        e.setCreatedAt(LocalDateTime.now());
        return e;
    }

    private static SessionSummary candidate(int version, long upTo, int expectedPrevVersion) {
        return new SessionSummary(null, 7L, "s1", version, upTo, "Goal: g",
                "{\"goal\":\"g\"}", "[]", 3, 2, "deepseek-flash", "v1", 5L,
                LocalDateTime.now());
    }

    @Test
    void lookupLatestMapsEntityAndMissingReturnsAvailableEmpty() {
        when(mapper.findLatest(7L, "s1")).thenReturn(entity(2, 30L));
        SessionSummaryService.LookupResult result = service.lookupLatest(7L, "s1");
        assertThat(result.available()).isTrue();
        assertThat(result.summary().version()).isEqualTo(2);
        assertThat(result.summary().upToMessageId()).isEqualTo(30L);
        assertThat(result.summary().summaryText()).isEqualTo("Goal: g");

        SessionSummaryService.LookupResult empty = service.lookupLatest(8L, "s2");
        assertThat(empty.available()).isTrue();
        assertThat(empty.summary()).isNull();
        assertThat(service.findLatestSafe(8L, "s2")).isEmpty();
    }

    @Test
    void lookupDegradesWhenTableMissingOrDbThrows() {
        when(mapper.findLatest(7L, "s1")).thenThrow(new RuntimeException("Table doesn't exist"));
        SessionSummaryService.LookupResult result = service.lookupLatest(7L, "s1");
        assertThat(result.available()).isFalse();
        assertThat(result.summary()).isNull();
        assertThat(service.findLatestSafe(7L, "s1")).isEmpty();
        assertThat(service.listVersionsSafe(7L, "s1", 10)).isEmpty();
    }

    @Test
    void saveVersionPersistsNextVersionAfterOptimisticCheck() {
        when(mapper.findLatest(7L, "s1")).thenReturn(entity(1, 10L));
        when(mapper.insert(any(uct8086.ai.persistence.SessionSummaryEntity.class)))
                .thenAnswer(inv -> {
                    uct8086.ai.persistence.SessionSummaryEntity e = inv.getArgument(0);
                    e.setId(99L);
                    return 1;
                });

        SessionSummaryService.SaveResult result =
                service.saveVersion(candidate(2, 20L, 1), 1, 10L);

        assertThat(result.saved()).isTrue();
        assertThat(result.conflict()).isFalse();
        assertThat(result.summary().id()).isEqualTo(99L);
        ArgumentCaptor<uct8086.ai.persistence.SessionSummaryEntity> captor =
                ArgumentCaptor.forClass(uct8086.ai.persistence.SessionSummaryEntity.class);
        verify(mapper).insert(captor.capture());
        assertThat(captor.getValue().getVersion()).isEqualTo(2);
        assertThat(captor.getValue().getUpToMessageId()).isEqualTo(20L);
        assertThat(captor.getValue().getSummaryText()).isEqualTo("Goal: g");
    }

    @Test
    void saveVersionRejectsStaleWriterWhenLatestAdvanced() {
        // Writer believed latest was v1/upTo10, but another request already saved v2/upTo20.
        when(mapper.findLatest(7L, "s1")).thenReturn(entity(2, 20L));

        SessionSummaryService.SaveResult result =
                service.saveVersion(candidate(2, 12L, 1), 1, 10L);

        assertThat(result.saved()).isFalse();
        assertThat(result.conflict()).isTrue();
        assertThat(result.error()).isEqualTo("version_conflict");
        verify(mapper, never()).insert(any(uct8086.ai.persistence.SessionSummaryEntity.class));
    }

    @Test
    void saveVersionTreatsDuplicateKeyAsConflictAndOtherErrorsAsFailure() {
        when(mapper.findLatest(7L, "s1")).thenReturn(null);
        when(mapper.insert(any(uct8086.ai.persistence.SessionSummaryEntity.class)))
                .thenThrow(new DuplicateKeyException("Duplicate entry 's1-1'"));
        SessionSummaryService.SaveResult duplicate =
                service.saveVersion(candidate(1, 5L, 0), 0, 0L);
        assertThat(duplicate.conflict()).isTrue();
        assertThat(duplicate.saved()).isFalse();

        when(mapper.insert(any(uct8086.ai.persistence.SessionSummaryEntity.class)))
                .thenThrow(new RuntimeException("db down"));
        SessionSummaryService.SaveResult failed =
                service.saveVersion(candidate(1, 5L, 0), 0, 0L);
        assertThat(failed.saved()).isFalse();
        assertThat(failed.conflict()).isFalse();
        assertThat(failed.error()).contains("db down");
    }

    @Test
    void listVersionsIsScopedAndClampsLimit() {
        when(mapper.findVersions(7L, "s1", 2)).thenReturn(List.of(entity(2, 20L), entity(1, 10L)));
        List<SessionSummary> versions = service.listVersionsSafe(7L, "s1", 2);
        assertThat(versions).extracting(SessionSummary::version).containsExactly(2, 1);
        when(mapper.findVersions(7L, "s1", 200)).thenReturn(List.of());
        assertThat(service.listVersionsSafe(7L, "s1", 9999)).isEmpty();
        verify(mapper).findVersions(7L, "s1", 200);
    }

    @Test
    void nullInputsAndNullMapperDegradeSafely() {
        assertThat(service.lookupLatest(null, "s1").available()).isFalse();
        assertThat(service.listVersionsSafe(7L, " ", 10)).isEmpty();
        SessionSummaryService noMapper = new SessionSummaryService(null);
        assertThat(noMapper.findLatestSafe(7L, "s1")).isEmpty();
        assertThat(noMapper.saveVersion(candidate(1, 1L, 0), 0, 0L).saved()).isFalse();
    }
}
