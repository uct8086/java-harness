package uct8086.ai.eval.service;

import org.junit.jupiter.api.Test;
import uct8086.ai.eval.persistence.EvalCanaryEventEntity;
import uct8086.ai.eval.persistence.EvalCanaryEventMapper;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EvalCanaryEventServiceTest {

    private final EvalCanaryEventMapper mapper = mock(EvalCanaryEventMapper.class);
    private final EvalCanaryEventService service = new EvalCanaryEventService(mapper);

    @Test
    void saveFillsCreatedAtWhenMissingAndInserts() {
        EvalCanaryEventEntity event = new EvalCanaryEventEntity();
        event.setSuiteId("smoke-compliance");

        EvalCanaryEventEntity saved = service.save(event);

        assertThat(saved.getCreatedAt()).isNotNull();
        verify(mapper).insert(event);
        assertThatThrownBy(() -> service.save(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void saveKeepsProvidedCreatedAt() {
        EvalCanaryEventEntity event = new EvalCanaryEventEntity();
        LocalDateTime created = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
        event.setCreatedAt(created);

        assertThat(service.save(event).getCreatedAt()).isEqualTo(created);
    }

    @Test
    void listRecentClampsLimitAndHandlesNullMapperResult() {
        EvalCanaryEventEntity row = new EvalCanaryEventEntity();
        row.setId(1L);
        when(mapper.findRecent(1)).thenReturn(List.of(row));

        assertThat(service.listRecent(0)).containsExactly(row);
        verify(mapper).findRecent(1);
        assertThat(service.listRecent(999)).isEmpty();
        verify(mapper).findRecent(100);
        assertThat(service.listRecent(20)).isEmpty();
        verify(mapper).findRecent(20);
    }

    @Test
    void latestAndCooldownAnchorLookup() {
        EvalCanaryEventEntity row = new EvalCanaryEventEntity();
        row.setId(7L);
        when(mapper.findLatest()).thenReturn(row);
        when(mapper.findLatestAlertAnchor("smoke-compliance")).thenReturn(row);

        assertThat(service.latest()).containsSame(row);
        assertThat(service.findCooldownAnchor("smoke-compliance")).containsSame(row);
        verify(mapper).findLatestAlertAnchor("smoke-compliance");

        assertThat(service.findCooldownAnchor(" ")).isEmpty();
        assertThat(service.findCooldownAnchor(null)).isEmpty();
        verify(mapper, times(1)).findLatestAlertAnchor(any());
    }

    @Test
    void cooldownPredicateUsesStrictlyBeforeBoundary() {
        LocalDateTime anchor = LocalDateTime.of(2026, 1, 2, 3, 0, 0);
        assertThat(EvalCanaryEventService.isWithinCooldown(anchor, anchor.plusSeconds(10), 1800))
                .isTrue();
        assertThat(EvalCanaryEventService.isWithinCooldown(anchor, anchor.plusSeconds(1799), 1800))
                .isTrue();
        assertThat(EvalCanaryEventService.isWithinCooldown(anchor, anchor.plusSeconds(1800), 1800))
                .isFalse();
        assertThat(EvalCanaryEventService.isWithinCooldown(anchor, anchor.plusSeconds(1801), 1800))
                .isFalse();
        assertThat(EvalCanaryEventService.isWithinCooldown(anchor, anchor, 0))
                .isFalse();
        assertThat(EvalCanaryEventService.isWithinCooldown(null, anchor, 1800))
                .isFalse();
        assertThat(EvalCanaryEventService.isWithinCooldown(anchor, null, 1800))
                .isFalse();
    }
}
