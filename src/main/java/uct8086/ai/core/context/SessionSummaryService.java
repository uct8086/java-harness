package uct8086.ai.core.context;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import uct8086.ai.persistence.SessionSummaryEntity;
import uct8086.ai.persistence.SessionSummaryMapper;

/**
 * Safe persistence facade for {@code harness_session_summary}.
 *
 * <p>Reads/writes are scoped by {@code userId + sessionId}; missing table or DB errors
 * are logged as warnings and degraded (empty lookup / failed save result), never thrown
 * into the chat path. Writes re-read the latest version + checkpoint and reject stale
 * writers (optimistic check) in addition to the {@code (session_id, version)} unique key,
 * so an older compression cannot overwrite a newer summary.
 */
@Service
public class SessionSummaryService {

    private static final Logger log = LoggerFactory.getLogger(SessionSummaryService.class);
    private static final int MAX_VERSIONS_LIMIT = 200;

    private final SessionSummaryMapper mapper;

    public SessionSummaryService(SessionSummaryMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * Look up the latest summary with an explicit availability flag (true when the query
     * itself succeeded, even if no row exists). Used by compression to distinguish
     * "no summary yet" from "table/DB unavailable" without repeatedly calling the LLM.
     */
    public LookupResult lookupLatest(Long userId, String sessionId) {
        if (userId == null || sessionId == null || sessionId.isBlank() || mapper == null) {
            return new LookupResult(false, null);
        }
        try {
            SessionSummaryEntity entity = mapper.findLatest(userId, sessionId);
            return new LookupResult(true, entity == null ? null : toDomain(entity));
        } catch (Exception e) {
            log.warn("[CONTEXT-COMPRESS] summary lookup failed userId={} sessionId={}: {}",
                    userId, sessionId, e.getMessage());
            return new LookupResult(false, null);
        }
    }

    /** Latest summary or empty when missing/unavailable (never throws). */
    public Optional<SessionSummary> findLatestSafe(Long userId, String sessionId) {
        return Optional.ofNullable(lookupLatest(userId, sessionId).summary());
    }

    /** All summary versions for replay, newest first; empty on missing table/DB error. */
    public List<SessionSummary> listVersionsSafe(Long userId, String sessionId, int limit) {
        if (userId == null || sessionId == null || sessionId.isBlank() || mapper == null) {
            return List.of();
        }
        int safeLimit = limit <= 0 ? 20 : Math.min(limit, MAX_VERSIONS_LIMIT);
        try {
            List<SessionSummaryEntity> rows = mapper.findVersions(userId, sessionId, safeLimit);
            if (rows == null || rows.isEmpty()) {
                return List.of();
            }
            List<SessionSummary> out = new ArrayList<>(rows.size());
            for (SessionSummaryEntity row : rows) {
                if (row != null) {
                    out.add(toDomain(row));
                }
            }
            return List.copyOf(out);
        } catch (Exception e) {
            log.warn("[CONTEXT-COMPRESS] summary versions query failed userId={} sessionId={}: {}",
                    userId, sessionId, e.getMessage());
            return List.of();
        }
    }

    /**
     * Insert a new immutable summary version if the latest persisted version/checkpoint
     * still matches the caller's snapshot. Returns a conflict result instead of
     * overwriting when another request advanced the session.
     */
    public SaveResult saveVersion(SessionSummary candidate, int expectedPrevVersion,
                                  long expectedPrevUpTo) {
        if (candidate == null || candidate.userId() == null || candidate.sessionId() == null
                || candidate.sessionId().isBlank()) {
            return SaveResult.saveError("invalid_candidate");
        }
        if (mapper == null) {
            return SaveResult.saveError("mapper_unavailable");
        }
        try {
            SessionSummaryEntity latest = mapper.findLatest(candidate.userId(), candidate.sessionId());
            int currentVersion = latest == null ? 0 : (latest.getVersion() == null ? 0 : latest.getVersion());
            long currentUpTo = latest == null
                    ? 0L : (latest.getUpToMessageId() == null ? 0L : latest.getUpToMessageId());
            if (currentVersion != expectedPrevVersion || currentUpTo != expectedPrevUpTo) {
                log.warn("[CONTEXT-COMPRESS] summary version conflict userId={} sessionId={} "
                                + "expectedVersion={} currentVersion={} expectedUpTo={} currentUpTo={}",
                        candidate.userId(), candidate.sessionId(), expectedPrevVersion,
                        currentVersion, expectedPrevUpTo, currentUpTo);
                return SaveResult.saveConflict();
            }
            if (candidate.version() != currentVersion + 1) {
                return SaveResult.saveError("non_monotonic_version");
            }
            SessionSummaryEntity entity = toEntity(candidate);
            mapper.insert(entity);
            SessionSummary saved = toDomain(entity);
            log.info("[CONTEXT-COMPRESS] summary version persisted userId={} sessionId={} version={} "
                            + "upToMessageId={} tokenCount={}",
                    saved.userId(), saved.sessionId(), saved.version(),
                    saved.upToMessageId(), saved.tokenCount());
            return SaveResult.saveOk(saved);
        } catch (DuplicateKeyException e) {
            log.warn("[CONTEXT-COMPRESS] duplicate summary version userId={} sessionId={} version={}",
                    candidate.userId(), candidate.sessionId(), candidate.version());
            return SaveResult.saveConflict();
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (msg.contains("Duplicate entry") || msg.contains("uk_session_summary")) {
                return SaveResult.saveConflict();
            }
            log.warn("[CONTEXT-COMPRESS] summary save failed userId={} sessionId={} version={}: {}",
                    candidate.userId(), candidate.sessionId(), candidate.version(), msg);
            return SaveResult.saveError(msg);
        }
    }

    private static SessionSummaryEntity toEntity(SessionSummary s) {
        SessionSummaryEntity e = new SessionSummaryEntity();
        e.setSessionId(s.sessionId());
        e.setUserId(s.userId());
        e.setVersion(s.version());
        e.setUpToMessageId(s.upToMessageId());
        e.setSummaryText(s.summaryText());
        e.setSummaryJson(s.summaryJson());
        e.setPinnedFactsJson(s.pinnedFactsJson());
        e.setTokenCount(s.tokenCount());
        e.setSourceMessageCount(s.sourceMessageCount());
        e.setModel(s.model());
        e.setPromptVersion(s.promptVersion());
        e.setDurationMs(s.durationMs());
        e.setCreatedAt(s.createdAt() == null ? LocalDateTime.now() : s.createdAt());
        return e;
    }

    private static SessionSummary toDomain(SessionSummaryEntity e) {
        return new SessionSummary(
                e.getId(),
                e.getUserId(),
                e.getSessionId(),
                e.getVersion() == null ? 0 : e.getVersion(),
                e.getUpToMessageId() == null ? 0L : e.getUpToMessageId(),
                e.getSummaryText(),
                e.getSummaryJson(),
                e.getPinnedFactsJson(),
                e.getTokenCount() == null ? 0 : e.getTokenCount(),
                e.getSourceMessageCount() == null ? 0 : e.getSourceMessageCount(),
                e.getModel(),
                e.getPromptVersion(),
                e.getDurationMs() == null ? 0L : e.getDurationMs(),
                e.getCreatedAt());
    }

    /** Result of looking up the latest summary, including storage availability. */
    public record LookupResult(boolean available, SessionSummary summary) {
        public LookupResult {
            // keep record simple
        }
    }

    /** Result of an optimistic version insert. */
    public record SaveResult(boolean saved, boolean conflict, SessionSummary summary, String error) {
        public static SaveResult saveOk(SessionSummary summary) {
            return new SaveResult(true, false, summary, null);
        }

        public static SaveResult saveConflict() {
            return new SaveResult(false, true, null, "version_conflict");
        }

        public static SaveResult saveError(String error) {
            return new SaveResult(false, false, null, error);
        }
    }
}
