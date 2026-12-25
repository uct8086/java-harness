package uct8086.ai.eval.service;

import org.springframework.stereotype.Service;
import uct8086.ai.eval.persistence.EvalCanaryEventEntity;
import uct8086.ai.eval.persistence.EvalCanaryEventMapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Persistence boundary for canary events ({@code eval_canary_event}) and cooldown lookup.
 * All reads are bounded (recent events clamp 1..100) and ordered newest first.
 */
@Service
public class EvalCanaryEventService {

    public static final int MAX_RECENT_EVENTS = 100;

    private final EvalCanaryEventMapper mapper;

    public EvalCanaryEventService(EvalCanaryEventMapper mapper) {
        this.mapper = mapper;
    }

    /** Insert one event row; fills {@code createdAt} when absent and returns the entity (with id). */
    public EvalCanaryEventEntity save(EvalCanaryEventEntity event) {
        if (event == null) {
            throw new IllegalArgumentException("event must not be null");
        }
        if (event.getCreatedAt() == null) {
            event.setCreatedAt(LocalDateTime.now());
        }
        mapper.insert(event);
        return event;
    }

    /** Most recent events, newest first; {@code limit} is clamped to 1..100. */
    public List<EvalCanaryEventEntity> listRecent(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, MAX_RECENT_EVENTS));
        List<EvalCanaryEventEntity> rows = mapper.findRecent(safeLimit);
        return rows == null ? List.of() : rows;
    }

    /** Latest event row (any status), if any. */
    public Optional<EvalCanaryEventEntity> latest() {
        return Optional.ofNullable(mapper.findLatest());
    }

    /**
     * Latest alert row for a suite whose webhook was actually attempted
     * ({@code alert_triggered=1} and {@code webhook_status in (SENT, FAILED)}). Used as
     * the cooldown anchor; {@code DISABLED} / {@code COOLDOWN} rows never anchor or
     * extend the window.
     */
    public Optional<EvalCanaryEventEntity> findCooldownAnchor(String suiteId) {
        if (suiteId == null || suiteId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(mapper.findLatestAlertAnchor(suiteId.trim()));
    }

    /**
     * Pure cooldown predicate: true when {@code now} is strictly before
     * {@code anchorTime + cooldownSeconds}. A non-positive cooldown or missing anchor
     * time is never in cooldown.
     */
    public static boolean isWithinCooldown(LocalDateTime anchorTime, LocalDateTime now,
                                           long cooldownSeconds) {
        if (anchorTime == null || now == null || cooldownSeconds <= 0) {
            return false;
        }
        return anchorTime.plusSeconds(cooldownSeconds).isAfter(now);
    }
}
