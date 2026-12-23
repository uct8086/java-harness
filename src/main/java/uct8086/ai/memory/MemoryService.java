package uct8086.ai.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import uct8086.ai.core.config.HarnessProperties;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Orchestration facade for long-term memory writes/reads.
 *
 * <p>Responsibilities:
 * <ul>
 *   <li>validate + normalize content via {@link MemorySanitizer} (secret rejection),</li>
 *   <li>deduplicate active entries by content hash for the same user,</li>
 *   <li>write append-only {@code harness_memory_history} rows for every mutation,</li>
 *   <li>soft-delete / restore / supersede / merge instead of silent overwrite,</li>
 *   <li>keep the optional pgvector index in sync (failures degrade gracefully),</li>
 *   <li>hybrid retrieval (vector first, MySQL keyword fallback) hydrated from MySQL.</li>
 * </ul>
 *
 * <p>Legacy {@link MemoryStore} methods remain available for old callers; new code should use
 * this service. All operations are scoped to {@code userId}.
 */
@Service
public class MemoryService {

    private static final Logger log = LoggerFactory.getLogger(MemoryService.class);

    public static final String ACTOR_USER = "user";
    public static final String ACTOR_AGENT = "agent";
    public static final String ACTOR_CONSOLIDATOR = "consolidator";
    public static final String ACTOR_MAINTENANCE = "maintenance";
    public static final String ACTOR_ADMIN = "admin";

    private static final int MAX_SEARCH_TOP_K = 100;

    private final MemoryMapper memoryMapper;
    private final MemoryHistoryMapper historyMapper;
    private final MemoryVectorService memoryVectorService;
    private final MemorySanitizer sanitizer;
    private final ObjectMapper objectMapper;
    private final HarnessProperties properties;

    public MemoryService(MemoryMapper memoryMapper,
                         MemoryHistoryMapper historyMapper,
                         MemoryVectorService memoryVectorService,
                         MemorySanitizer sanitizer,
                         ObjectMapper objectMapper,
                         HarnessProperties properties) {
        this.memoryMapper = memoryMapper;
        this.historyMapper = historyMapper;
        this.memoryVectorService = memoryVectorService;
        this.sanitizer = sanitizer;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    // ========== Writes ==========

    /**
     * Save a memory entry: validate/normalize, dedupe by content hash, insert/update the
     * MySQL row, write history and sync the vector index.
     *
     * @throws MemoryValidationException when content is blank or contains a secret, or an
     *                                   existing id belongs to another user
     */
    @Transactional
    public MemoryEntry save(Long userId, MemoryEntry entry, String actor, String sessionId, String reason) {
        if (userId == null) {
            throw new MemoryValidationException("userId 不能为空");
        }
        if (entry == null) {
            throw new MemoryValidationException("记忆内容不能为空");
        }
        MemorySanitizer.SanitizeResult sanitized = sanitizer.sanitizeOrReject(entry.content());
        if (!sanitized.accepted()) {
            log.warn("[MEMORY-SAVE] rejected userId={} actor={} reason={}", userId, actor, sanitized.reason());
            throw new MemoryValidationException("记忆未保存: " + sanitized.reason());
        }

        Instant now = Instant.now();
        String id = entry.id() == null || entry.id().isBlank()
                ? UUID.randomUUID().toString() : entry.id();
        MemoryEntry normalized = normalizeEntry(userId, entry, id, sanitized.normalizedContent(),
                sanitized.contentHash(), now, entry.supersedesId(), actor, sessionId);

        // Explicit update path: id already exists.
        MemoryEntity existingById = memoryMapper.selectById(id);
        if (existingById != null) {
            if (!userId.equals(existingById.getUserId())) {
                throw new MemoryValidationException("无权修改该记忆: " + id);
            }
            MemoryEntry before = existingById.toEntry();
            MemoryEntry updated = mergeUpdate(userId, before, normalized, now);
            memoryMapper.updateById(MemoryEntity.from(userId, updated));
            writeHistory(userId, id, MemoryHistoryEntry.ACTION_UPDATE, before, updated,
                    actor, sessionId, reason, true);
            syncVector(userId, updated);
            log.info("[MEMORY-SAVE] userId={} id={} action=update category={} kind={} actor={}",
                    userId, id, updated.category(), updated.kind(), actor);
            return updated;
        }

        // Dedupe: same user + same active content hash -> merge metadata, do not add duplicate row.
        if (properties.getMemory().isDedupeEnabled() && sanitized.contentHash() != null) {
            List<MemoryEntity> duplicates =
                    memoryMapper.findActiveByUserIdAndContentHash(userId, sanitized.contentHash());
            if (duplicates != null && !duplicates.isEmpty()) {
                MemoryEntity existing = chooseBest(duplicates);
                MemoryEntry before = existing.toEntry();
                MemoryEntry merged = mergeDuplicateEntry(userId, before, normalized, now);
                memoryMapper.updateById(MemoryEntity.from(userId, merged));
                writeHistory(userId, existing.getId(), MemoryHistoryEntry.ACTION_UPDATE, before, merged,
                        actor, sessionId, "dedupe: " + (reason == null ? "same content" : reason), true);
                syncVector(userId, merged);
                log.info("[MEMORY-SAVE] userId={} id={} action=dedupe category={} kind={} importance={} actor={}",
                        userId, merged.id(), merged.category(), merged.kind(), merged.importance(), actor);
                return merged;
            }
        }

        MemoryEntity entity = MemoryEntity.from(userId, normalized);
        memoryMapper.insert(entity);
        writeHistory(userId, id, MemoryHistoryEntry.ACTION_ADD, null, normalized, actor, sessionId, reason, true);
        syncVector(userId, normalized);
        log.info("[MEMORY-SAVE] userId={} id={} action=add category={} kind={} importance={} source={} actor={}",
                userId, id, normalized.category(), normalized.kind(), normalized.importance(),
                normalized.sourceType(), actor);
        return normalized;
    }

    public MemoryEntry save(Long userId, MemoryEntry entry) {
        return save(userId, entry, ACTOR_USER, null, "save");
    }

    /**
     * Update an existing memory through the same validate/normalize/history path as save.
     */
    public MemoryEntry update(Long userId, MemoryEntry entry, String actor, String sessionId, String reason) {
        return save(userId, entry, actor, sessionId, reason);
    }

    /**
     * Soft-delete (forget) a memory: status becomes {@code forgotten}, validity closes,
     * history is appended and the vector index entry is removed. Ownership is enforced.
     */
    @Transactional
    public boolean forget(Long userId, String id, String actor, String reason) {
        if (userId == null || id == null || id.isBlank()) {
            return false;
        }
        MemoryEntity existing = memoryMapper.selectById(id);
        if (existing == null || !userId.equals(existing.getUserId())) {
            log.warn("[MEMORY-FORGET] userId={} id={} not found or not owned", userId, id);
            return false;
        }
        MemoryEntry before = existing.toEntry();
        if (MemoryStatus.FORGOTTEN.value().equals(before.status())) {
            log.info("[MEMORY-FORGET] userId={} id={} already forgotten (idempotent)", userId, id);
            return true;
        }
        Instant now = Instant.now();
        int updated = memoryMapper.markForgotten(userId, id, toLocal(now));
        if (updated <= 0) {
            log.warn("[MEMORY-FORGET] userId={} id={} markForgotten affected {} rows", userId, id, updated);
            return false;
        }
        MemoryEntry after = copyWithStatus(before, MemoryStatus.FORGOTTEN, now);
        writeHistory(userId, id, MemoryHistoryEntry.ACTION_FORGET, before, after,
                actor, null, reason, true);
        syncVectorDelete(userId, id);
        log.info("[MEMORY-FORGET] userId={} id={} actor={} reason={}", userId, id, actor, reason);
        return true;
    }

    public boolean forget(Long userId, String id) {
        return forget(userId, id, ACTOR_USER, "forget");
    }

    /**
     * Restore a forgotten/superseded memory back to active, append history and rebuild the
     * vector index.
     *
     * @return the restored entry, or {@code null} when not found / not owned
     */
    @Transactional
    public MemoryEntry restore(Long userId, String id, String actor, String sessionId, String reason) {
        if (userId == null || id == null || id.isBlank()) {
            return null;
        }
        MemoryEntity existing = memoryMapper.selectById(id);
        if (existing == null || !userId.equals(existing.getUserId())) {
            log.warn("[MEMORY-RESTORE] userId={} id={} not found or not owned", userId, id);
            return null;
        }
        MemoryEntry before = existing.toEntry();
        if (MemoryStatus.ACTIVE.value().equals(before.status()) && before.deletedAt() == null) {
            return before;
        }
        Instant now = Instant.now();
        int updated = memoryMapper.markRestored(userId, id, toLocal(now));
        if (updated <= 0) {
            log.warn("[MEMORY-RESTORE] userId={} id={} markRestored affected {} rows", userId, id, updated);
            return null;
        }
        MemoryEntry after = copyWithStatus(before, MemoryStatus.ACTIVE, now);
        writeHistory(userId, id, MemoryHistoryEntry.ACTION_RESTORE, before, after,
                actor, sessionId, reason, true);
        syncVector(userId, after);
        log.info("[MEMORY-RESTORE] userId={} id={} actor={} reason={}", userId, id, actor, reason);
        return after;
    }

    public MemoryEntry restore(Long userId, String id) {
        return restore(userId, id, ACTOR_USER, null, "restore");
    }

    /**
     * Supersede an old memory with a new one (non-silent conflict handling): the old row
     * becomes {@code superseded} with {@code valid_to}, the new row records
     * {@code supersedes_id}, both mutations are recorded in history and the vector index is
     * updated.
     */
    @Transactional
    public MemoryEntry supersede(Long userId, String oldId, MemoryEntry newEntry,
                                 String actor, String sessionId, String reason) {
        if (userId == null || oldId == null || oldId.isBlank()) {
            throw new MemoryValidationException("oldId 不能为空");
        }
        if (newEntry == null) {
            throw new MemoryValidationException("新记忆内容不能为空");
        }
        MemoryEntity oldEntity = memoryMapper.selectById(oldId);
        if (oldEntity == null || !userId.equals(oldEntity.getUserId())) {
            throw new MemoryValidationException("旧记忆不存在或无权修改: " + oldId);
        }
        MemorySanitizer.SanitizeResult sanitized = sanitizer.sanitizeOrReject(newEntry.content());
        if (!sanitized.accepted()) {
            throw new MemoryValidationException("新记忆未保存: " + sanitized.reason());
        }

        Instant now = Instant.now();
        MemoryEntry oldBefore = oldEntity.toEntry();
        memoryMapper.markSuperseded(userId, oldId, toLocal(now));
        MemoryEntry oldAfter = copyWithStatus(oldBefore, MemoryStatus.SUPERSEDED, now);
        writeHistory(userId, oldId, MemoryHistoryEntry.ACTION_SUPERSEDE, oldBefore, oldAfter,
                actor, sessionId, reason, true);

        String newId = newEntry.id() == null || newEntry.id().isBlank() || oldId.equals(newEntry.id())
                ? UUID.randomUUID().toString() : newEntry.id();
        MemoryEntry normalized = normalizeEntry(userId, newEntry, newId, sanitized.normalizedContent(),
                sanitized.contentHash(), now, oldId, actor, sessionId);
        memoryMapper.insert(MemoryEntity.from(userId, normalized));
        writeHistory(userId, newId, MemoryHistoryEntry.ACTION_ADD, null, normalized,
                actor, sessionId, "supersedes " + oldId + (reason == null ? "" : ": " + reason), true);
        syncVectorDelete(userId, oldId);
        syncVector(userId, normalized);
        log.info("[MEMORY-SAVE] userId={} id={} action=supersede oldId={} actor={}",
                userId, newId, oldId, actor);
        return normalized;
    }

    /**
     * Merge a duplicate active row into a keeper active row: the duplicate becomes
     * {@code superseded}, a {@code merge} history row is appended and its vector entry is
     * removed. Used by {@link MemoryMaintenanceService}.
     */
    @Transactional
    public boolean mergeDuplicate(Long userId, String keeperId, String duplicateId, String actor, String reason) {
        if (userId == null || keeperId == null || duplicateId == null
                || keeperId.isBlank() || duplicateId.isBlank() || keeperId.equals(duplicateId)) {
            return false;
        }
        MemoryEntity keeper = memoryMapper.selectById(keeperId);
        MemoryEntity duplicate = memoryMapper.selectById(duplicateId);
        if (keeper == null || duplicate == null
                || !userId.equals(keeper.getUserId()) || !userId.equals(duplicate.getUserId())) {
            return false;
        }
        MemoryEntry keeperEntry = keeper.toEntry();
        MemoryEntry duplicateBefore = duplicate.toEntry();
        if (!MemoryStatus.ACTIVE.value().equals(duplicateBefore.status())) {
            return false;
        }
        Instant now = Instant.now();
        int updated = memoryMapper.markSuperseded(userId, duplicateId, toLocal(now));
        if (updated <= 0) {
            return false;
        }
        writeHistory(userId, duplicateId, MemoryHistoryEntry.ACTION_MERGE,
                duplicateBefore, keeperEntry, actor, null,
                "merged into " + keeperId + (reason == null ? "" : ": " + reason), true);
        syncVectorDelete(userId, duplicateId);
        log.info("[MEMORY-MERGE] userId={} duplicate={} keeper={} actor={}", userId, duplicateId, keeperId, actor);
        return true;
    }

    // ========== Reads ==========

    /**
     * Full-text/keyword search over active rows for the given user (used by the legacy API).
     */
    public List<MemoryEntry> searchKeyword(Long userId, String keyword) {
        if (userId == null || keyword == null || keyword.isBlank()) {
            return List.of();
        }
        return memoryMapper.searchByUserId(userId, keyword.trim())
                .stream().map(MemoryEntity::toEntry).toList();
    }

    public List<MemoryEntry> listActive(Long userId) {
        if (userId == null) {
            return List.of();
        }
        List<MemoryEntity> entities = memoryMapper.findActiveByUserIdOrderByPriority(userId);
        return entities == null ? List.of()
                : entities.stream().map(MemoryEntity::toEntry).toList();
    }

    /**
     * Hybrid memory search: vector retrieval first (when enabled and pgvector available),
     * MySQL keyword fallback to fill the topK, priority sorting
     * (verified > importance > recency) and best-effort access tracking.
     */
    public MemorySearchResult search(Long userId, String query, MemorySearchOptions options) {
        if (userId == null || query == null || query.isBlank()) {
            return MemorySearchResult.empty();
        }
        MemorySearchOptions opts = options != null ? options
                : new MemorySearchOptions(properties.getMemory().getSearchTopK(), null, null);
        int topK = opts.topK() > 0 ? Math.min(opts.topK(), MAX_SEARCH_TOP_K)
                : properties.getMemory().getSearchTopK();
        String q = query.trim();
        Map<String, MemoryEntry> merged = new LinkedHashMap<>();
        int vectorHits = 0;
        int keywordHits = 0;

        if (properties.getMemory().isVectorSearchEnabled() && memoryVectorService.isAvailable()) {
            try {
                int candidateK = Math.max(topK * 2, topK + 2);
                List<MemoryEntry> vectorEntries = memoryVectorService.search(userId, q, candidateK);
                if (vectorEntries != null) {
                    for (MemoryEntry entry : vectorEntries) {
                        if (!matchesOptions(userId, entry, opts) || merged.containsKey(entry.id())) {
                            continue;
                        }
                        merged.put(entry.id(), entry);
                        vectorHits++;
                    }
                }
            } catch (Exception e) {
                log.warn("[MEMORY-SEARCH] vector retrieval failed for user {}: {}", userId, e.getMessage());
            }
        }

        if (merged.size() < topK) {
            try {
                List<MemoryEntity> keywordEntities = memoryMapper.searchByUserId(userId, q);
                if (keywordEntities != null) {
                    for (MemoryEntity entity : keywordEntities) {
                        MemoryEntry entry = entity.toEntry();
                        if (!matchesOptions(userId, entry, opts) || merged.containsKey(entry.id())) {
                            continue;
                        }
                        merged.put(entry.id(), entry);
                        keywordHits++;
                    }
                }
            } catch (Exception e) {
                log.warn("[MEMORY-SEARCH] keyword fallback failed for user {}: {}", userId, e.getMessage());
            }
        }

        List<MemoryEntry> candidates = new ArrayList<>(merged.values());
        candidates.sort(priorityComparator());
        if (candidates.size() > topK) {
            candidates = new ArrayList<>(candidates.subList(0, topK));
        }

        // Best-effort access tracking; never block a search because of an audit update failure.
        Instant now = Instant.now();
        LocalDateTime nowLdt = toLocal(now);
        for (MemoryEntry entry : candidates) {
            try {
                memoryMapper.incrementAccess(userId, entry.id(), nowLdt);
            } catch (Exception e) {
                log.debug("[MEMORY-SEARCH] access tracking failed for {}: {}", entry.id(), e.getMessage());
            }
        }

        String strategy;
        if (vectorHits > 0 && keywordHits > 0) {
            strategy = "hybrid";
        } else if (vectorHits > 0) {
            strategy = "vector";
        } else if (keywordHits > 0) {
            strategy = "keyword";
        } else {
            strategy = "none";
        }
        log.info("[MEMORY-SEARCH] userId={} query='{}' strategy={} candidates={} returned={}",
                userId, truncate(q, 50), strategy, merged.size(), candidates.size());
        return new MemorySearchResult(candidates, strategy, merged.size());
    }

    public MemorySearchResult search(Long userId, String query, int topK) {
        return search(userId, query, MemorySearchOptions.of(topK));
    }

    /**
     * Append-only history for one memory, newest first.
     */
    public List<MemoryHistoryEntry> getHistory(Long userId, String memoryId) {
        if (userId == null || memoryId == null || memoryId.isBlank()) {
            return List.of();
        }
        List<MemoryHistoryEntity> rows =
                historyMapper.findByUserIdAndMemoryIdOrderByCreatedAtDesc(userId, memoryId);
        return rows == null ? List.of() : rows.stream().map(MemoryHistoryEntity::toEntry).toList();
    }

    // ========== Internal helpers ==========

    private MemoryEntry normalizeEntry(Long userId, MemoryEntry entry, String id, String normalizedContent,
                                       String contentHash, Instant now, String supersedesId,
                                       String actor, String sessionId) {
        String sourceRef = entry.sourceRef();
        if (sourceRef == null || sourceRef.isBlank()) {
            sourceRef = sessionId;
        }
        Integer importance = entry.importance() != null
                ? entry.importance()
                : properties.getMemory().getDefaultImportance();
        String sourceType = entry.sourceType();
        if (sourceType == null || sourceType.isBlank()) {
            sourceType = defaultSourceForActor(actor);
        }
        return new MemoryEntry(
                id,
                truncate(entry.category(), 64),
                normalizedContent,
                entry.createdAt() != null ? entry.createdAt() : now,
                now,
                "user",
                String.valueOf(userId),
                MemoryKind.normalize(entry.kind(), MemoryKind.FACT),
                MemoryStatus.ACTIVE.value(),
                MemorySourceType.normalize(sourceType, MemorySourceType.USER_STATED),
                truncate(sourceRef, 255),
                MemoryEntry.clampImportance(importance),
                Boolean.TRUE.equals(entry.verified()),
                clampConfidence(entry.confidence()),
                supersedesId,
                contentHash,
                entry.accessCount() == null ? 0 : Math.max(0, entry.accessCount()),
                entry.lastAccessedAt(),
                entry.validFrom() != null ? entry.validFrom() : now,
                null,
                null
        );
    }

    private MemoryEntry mergeUpdate(Long userId, MemoryEntry before, MemoryEntry incoming, Instant now) {
        int importance = Math.max(before.importance() == null ? 0 : before.importance(),
                incoming.importance() == null ? 0 : incoming.importance());
        return new MemoryEntry(
                before.id(),
                incoming.category(),
                incoming.content(),
                before.createdAt(),
                now,
                "user",
                String.valueOf(userId),
                incoming.kind(),
                MemoryStatus.ACTIVE.value(),
                incoming.sourceType(),
                incoming.sourceRef() != null && !incoming.sourceRef().isBlank()
                        ? incoming.sourceRef() : before.sourceRef(),
                MemoryEntry.clampImportance(importance),
                Boolean.TRUE.equals(before.verified()) || Boolean.TRUE.equals(incoming.verified()),
                maxConfidence(before.confidence(), incoming.confidence()),
                before.supersedesId() != null ? before.supersedesId() : incoming.supersedesId(),
                incoming.contentHash(),
                before.accessCount(),
                before.lastAccessedAt(),
                before.validFrom() != null ? before.validFrom() : incoming.validFrom(),
                null,
                null
        );
    }

    private MemoryEntry mergeDuplicateEntry(Long userId, MemoryEntry before, MemoryEntry incoming, Instant now) {
        String category = before.category();
        if ((category == null || "general".equalsIgnoreCase(category))
                && incoming.category() != null && !"general".equalsIgnoreCase(incoming.category())) {
            category = incoming.category();
        }
        String kind = before.kind();
        if ("fact".equalsIgnoreCase(kind) && incoming.kind() != null && !"fact".equalsIgnoreCase(incoming.kind())) {
            kind = incoming.kind();
        }
        String sourceType = moreTrusted(before.sourceType(), incoming.sourceType());
        String sourceRef = before.sourceRef() != null && !before.sourceRef().isBlank()
                ? before.sourceRef() : incoming.sourceRef();
        int importance = Math.max(before.importance() == null ? 0 : before.importance(),
                incoming.importance() == null ? 0 : incoming.importance());
        return new MemoryEntry(
                before.id(),
                category,
                before.content(),
                before.createdAt(),
                now,
                "user",
                String.valueOf(userId),
                kind,
                MemoryStatus.ACTIVE.value(),
                sourceType,
                sourceRef,
                MemoryEntry.clampImportance(importance),
                Boolean.TRUE.equals(before.verified()) || Boolean.TRUE.equals(incoming.verified()),
                maxConfidence(before.confidence(), incoming.confidence()),
                before.supersedesId(),
                before.contentHash(),
                before.accessCount(),
                before.lastAccessedAt(),
                before.validFrom(),
                before.validTo(),
                before.deletedAt()
        );
    }

    private MemoryEntry copyWithStatus(MemoryEntry entry, MemoryStatus status, Instant now) {
        boolean forgotten = status == MemoryStatus.FORGOTTEN;
        boolean superseded = status == MemoryStatus.SUPERSEDED;
        Instant validTo = superseded ? now : (forgotten ? (entry.validTo() != null ? entry.validTo() : now) : null);
        Instant deletedAt = forgotten ? (entry.deletedAt() != null ? entry.deletedAt() : now) : null;
        return new MemoryEntry(
                entry.id(), entry.category(), entry.content(), entry.createdAt(), now,
                entry.scopeType(), entry.scopeId(), entry.kind(), status.value(),
                entry.sourceType(), entry.sourceRef(), entry.importance(), entry.verified(),
                entry.confidence(), entry.supersedesId(), entry.contentHash(), entry.accessCount(),
                entry.lastAccessedAt(), entry.validFrom(), validTo, deletedAt);
    }

    private static boolean matchesOptions(Long userId, MemoryEntry entry, MemorySearchOptions options) {
        if (entry == null || entry.id() == null) {
            return false;
        }
        if (!MemoryStatus.ACTIVE.value().equals(MemoryStatus.from(entry.status()).value())) {
            return false;
        }
        String userIdStr = String.valueOf(userId);
        if (entry.scopeType() != null && !entry.scopeType().isBlank()
                && !"user".equalsIgnoreCase(entry.scopeType())) {
            return false;
        }
        if (entry.scopeId() != null && !entry.scopeId().isBlank()
                && !userIdStr.equals(entry.scopeId())) {
            return false;
        }
        if (options.category() != null && !options.category().isBlank()
                && !options.category().trim().equalsIgnoreCase(entry.category())) {
            return false;
        }
        if (options.kind() != null && !options.kind().isBlank()
                && !options.kind().trim().equalsIgnoreCase(entry.kind())) {
            return false;
        }
        return true;
    }

    private static Comparator<MemoryEntry> priorityComparator() {
        return Comparator
                .comparing((MemoryEntry e) -> Boolean.TRUE.equals(e.verified()), Comparator.reverseOrder())
                .thenComparing(e -> e.importance() == null ? 0 : e.importance(), Comparator.reverseOrder())
                .thenComparing(e -> e.updatedAt() == null ? Instant.EPOCH : e.updatedAt(), Comparator.reverseOrder())
                .thenComparing(e -> e.createdAt() == null ? Instant.EPOCH : e.createdAt(), Comparator.reverseOrder())
                .thenComparing(e -> e.id() == null ? "" : e.id());
    }

    private static MemoryEntity chooseBest(List<MemoryEntity> entities) {
        return entities.stream()
                .sorted(Comparator
                        .comparing((MemoryEntity e) -> Boolean.TRUE.equals(e.getVerified()), Comparator.reverseOrder())
                        .thenComparing(e -> e.getImportance() == null ? 0 : e.getImportance(), Comparator.reverseOrder())
                        .thenComparing(e -> e.getCreatedAt() == null
                                ? LocalDateTime.MAX : e.getCreatedAt()))
                .findFirst()
                .orElse(entities.get(0));
    }

    private static String moreTrusted(String a, String b) {
        String na = MemorySourceType.normalize(a, MemorySourceType.USER_STATED);
        String nb = MemorySourceType.normalize(b, MemorySourceType.USER_STATED);
        return sourceTrustRank(nb) > sourceTrustRank(na) ? nb : na;
    }

    private static int sourceTrustRank(String sourceType) {
        MemorySourceType type = MemorySourceType.from(sourceType);
        if (type == null) {
            return 0;
        }
        return switch (type) {
            case TOOL_VERIFIED -> 5;
            case USER_STATED -> 4;
            case CONSOLIDATOR -> 3;
            case IMPORTED -> 2;
            case AGENT_INFERRED -> 1;
        };
    }

    private static String defaultSourceForActor(String actor) {
        if (ACTOR_CONSOLIDATOR.equalsIgnoreCase(actor)) {
            return MemorySourceType.CONSOLIDATOR.value();
        }
        if (ACTOR_AGENT.equalsIgnoreCase(actor)) {
            return MemorySourceType.AGENT_INFERRED.value();
        }
        return MemorySourceType.USER_STATED.value();
    }

    private static Double clampConfidence(Double confidence) {
        if (confidence == null) {
            return null;
        }
        return Math.max(0.0, Math.min(1.0, confidence));
    }

    private static Double maxConfidence(Double a, Double b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return Math.max(a, b);
    }

    private void writeHistory(Long userId, String memoryId, String action,
                              MemoryEntry before, MemoryEntry after, String actor,
                              String sessionId, String reason, boolean undoable) {
        MemoryHistoryEntity entity = MemoryHistoryEntity.from(
                userId, memoryId, action,
                toJson(before), toJson(after),
                actor == null || actor.isBlank() ? ACTOR_USER : actor,
                sessionId, reason, undoable);
        try {
            historyMapper.insert(entity);
            log.info("[MEMORY-HISTORY] userId={} memory={} action={} actor={} session={}",
                    userId, memoryId, action, entity.getActor(), sessionId);
        } catch (Exception e) {
            // History must not break the primary write; log loudly so missing migration is visible.
            log.warn("[MEMORY-HISTORY] failed to write history userId={} memory={} action={}: {}",
                    userId, memoryId, action, e.getMessage());
        }
    }

    private String toJson(MemoryEntry entry) {
        if (entry == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(entry);
        } catch (Exception e) {
            log.warn("[MEMORY-HISTORY] failed to serialize memory {}: {}", entry.id(), e.getMessage());
            return null;
        }
    }

    private void syncVector(Long userId, MemoryEntry entry) {
        try {
            memoryVectorService.index(userId, entry);
        } catch (Exception e) {
            log.warn("[MEMORY-SAVE] vector index sync failed for {}: {}", entry.id(), e.getMessage());
        }
    }

    private void syncVectorDelete(Long userId, String id) {
        try {
            memoryVectorService.delete(userId, id);
        } catch (Exception e) {
            log.warn("[MEMORY-FORGET] vector delete failed for {}: {}", id, e.getMessage());
        }
    }

    private static LocalDateTime toLocal(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        String trimmed = s.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }
}
