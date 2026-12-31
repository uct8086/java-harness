package uct8086.ai.memory.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import uct8086.ai.core.config.HarnessProperties;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import uct8086.ai.memory.merge.MemoryMergeAdvisor;
import uct8086.ai.memory.merge.MemoryTextMatcher;
import uct8086.ai.memory.merge.MergeDecision;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.model.MemoryHistoryEntry;
import uct8086.ai.memory.model.MemoryKind;
import uct8086.ai.memory.model.MemorySearchOptions;
import uct8086.ai.memory.model.MemorySearchResult;
import uct8086.ai.memory.model.MemorySourceType;
import uct8086.ai.memory.model.MemoryStatus;
import uct8086.ai.memory.model.MemoryValidationException;
import uct8086.ai.memory.persistence.MemoryEntity;
import uct8086.ai.memory.persistence.MemoryHistoryEntity;
import uct8086.ai.memory.persistence.MemoryHistoryMapper;
import uct8086.ai.memory.persistence.MemoryMapper;
import uct8086.ai.memory.persistence.MemoryStore;
import uct8086.ai.memory.support.MemoryProfileRules;
import uct8086.ai.memory.support.MemorySanitizer;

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
 *   <li>relevance-first hybrid retrieval (vector recall always merged with MySQL token
 *       keyword recall) hydrated from MySQL.</li>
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
    public static final String ACTOR_EVAL = "eval";

    private static final int MAX_SEARCH_TOP_K = 100;
    private static final int MAX_QUERY_TOKENS = 16;
    private static final int MAX_TOKEN_LENGTH = 32;
    private static final int MAX_KEYWORD_CANDIDATES = 200;

    /** Relevance-first scoring weights; priority terms are deliberately small boosts. */
    static final double KEYWORD_SCORE_WEIGHT = 0.5;
    static final double VECTOR_RRF_K = 60.0;
    static final double VERIFIED_BOOST = 0.15;
    static final double IMPORTANCE_BOOST = 0.03;
    static final double USER_STATED_BOOST = 0.05;
    static final double RECENCY_BOOST_MAX = 0.05;
    private static final double RECENCY_HALF_LIFE_DAYS = 30.0;

    private static final Pattern QUERY_TOKEN_RUN =
            Pattern.compile("[a-z0-9_.-]+|[\\u4e00-\\u9fff]+");

    /**
     * Generic/conversational stopwords filtered out during query token extraction.
     * They must never contribute keyword relevance (e.g. {@code 公司} would otherwise
     * recall any memory that merely mentions a company), while the raw query itself
     * is left untouched.
     */
    static final Set<String> QUERY_STOPWORDS = Set.of(
            // Chinese single-character function words
            "的", "了", "吗", "呢", "啊", "呀", "吧", "哦", "嗯", "是", "在", "有", "和", "与", "或",
            "就", "都", "也", "还", "又", "很", "太", "更", "最", "不", "没", "无", "我", "你", "您",
            "他", "她", "它", "这", "那", "哪", "几",
            // Chinese conversational / question / generic words & bigrams
            "公司", "目前", "现在", "请问", "一下", "一些", "一点", "怎么", "什么", "多少", "有几",
            "几天", "几个", "几点", "多久", "这个", "那个", "这些", "那些", "这种", "那种", "这里",
            "那里", "这样", "那样", "是否", "是不是", "还是", "可以", "能否", "能不能", "可不可以",
            "有没有", "我想", "我在", "我们", "你们", "他们", "咱们", "我的", "你的", "他的", "哪些",
            "哪个", "哪里", "哪儿", "谁", "如何", "怎样", "为什么", "帮我", "帮忙", "麻烦", "谢谢",
            "你好", "您好", "的话", "关于", "以及", "或者", "但是", "因为", "所以", "如果", "然后",
            "还有", "另外", "其实", "就是", "只是", "不过", "而且", "并且",
            // English common stopwords
            "a", "an", "the", "is", "are", "was", "were", "be", "been", "being", "am", "do", "does",
            "did", "have", "has", "had", "i", "me", "my", "we", "our", "you", "your", "he", "she",
            "it", "its", "they", "them", "their", "this", "that", "these", "those", "of", "in", "on",
            "at", "to", "for", "from", "with", "by", "about", "as", "and", "or", "but", "if", "then",
            "so", "not", "no", "yes", "what", "which", "who", "whom", "whose", "how", "when", "where",
            "why", "whether", "many", "much", "can",
            "could", "should", "would", "will", "shall", "may", "might", "must", "please", "hi",
            "hello", "thanks", "thank", "just", "very", "some", "any", "all", "more", "most", "other",
            "into", "over", "under", "again", "also", "too", "only", "own", "same", "than", "there",
            "here", "up", "down", "out", "off");

    private final MemoryMapper memoryMapper;
    private final MemoryHistoryMapper historyMapper;
    private final MemoryVectorService memoryVectorService;
    private final MemoryMergeAdvisor mergeAdvisor;
    private final MemorySanitizer sanitizer;
    private final ObjectMapper objectMapper;
    private final HarnessProperties properties;

    public MemoryService(MemoryMapper memoryMapper,
                         MemoryHistoryMapper historyMapper,
                         MemoryVectorService memoryVectorService,
                         MemoryMergeAdvisor mergeAdvisor,
                         MemorySanitizer sanitizer,
                         ObjectMapper objectMapper,
                         HarnessProperties properties) {
        this.memoryMapper = memoryMapper;
        this.historyMapper = historyMapper;
        this.memoryVectorService = memoryVectorService;
        this.mergeAdvisor = mergeAdvisor;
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

        // Semantic dedupe/merge for ordinary new entries: vector-similar same-topic active
        // candidates are deterministically containment-merged or reviewed by the LLM advisor
        // before falling back to inserting a new row. Explicit-id updates, supersede rows,
        // eval fixtures and summary rows never enter this path.
        if (isSemanticCandidate(entry, actor)) {
            MemoryEntry semanticMerged = trySemanticDedupe(
                    userId, normalized, actor, sessionId, reason, now);
            if (semanticMerged != null) {
                return semanticMerged;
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
     * Hard-delete a memory row (used by eval fixture cleanup so repeated epochs/runs do
     * not accumulate forgotten duplicates and a subsequent identical seed creates a fresh
     * active row). Ownership is enforced; the vector index entry is removed best-effort
     * and an append-only history row ({@code action=delete}) is written first.
     *
     * @return {@code true} when the row was deleted
     */
    @Transactional
    public boolean deletePermanently(Long userId, String id, String actor, String reason) {
        if (userId == null || id == null || id.isBlank()) {
            return false;
        }
        MemoryEntity existing = memoryMapper.selectById(id);
        if (existing == null || !userId.equals(existing.getUserId())) {
            log.warn("[MEMORY-DELETE] userId={} id={} not found or not owned", userId, id);
            return false;
        }
        MemoryEntry before = existing.toEntry();
        writeHistory(userId, id, "delete", before, null, actor, null, reason, false);
        int deleted = memoryMapper.deleteById(id);
        syncVectorDelete(userId, id);
        log.info("[MEMORY-DELETE] userId={} id={} deleted={} actor={} reason={}",
                userId, id, deleted, actor, reason);
        return deleted > 0;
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
     * Relevance-first hybrid memory search: vector recall (when enabled and pgvector available)
     * is always merged with MySQL token keyword recall (English/number tokens + CJK bigrams),
     * candidates are scored by keyword matches + vector RRF rank + a small priority boost,
     * sorted by score, truncated to topK and best-effort access-tracked.
     *
     * <p>Priority (verified/importance/source/recency) only acts as a small boost and a
     * tie-breaker via {@link #priorityComparator()}; it never outranks strong relevance, so a
     * recent low-importance user-stated memory that matches the query is not pushed out by
     * older high-importance unrelated entries.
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
        List<String> tokens = extractQueryTokens(q);
        Map<String, Candidate> candidates = new LinkedHashMap<>();
        int vectorHits = 0;
        int keywordHits = 0;

        if (properties.getMemory().isVectorSearchEnabled() && memoryVectorService.isAvailable()) {
            try {
                int candidateK = Math.min(MAX_SEARCH_TOP_K, Math.max(topK * 3, topK + 8));
                List<MemoryEntry> vectorEntries = memoryVectorService.search(userId, q, candidateK);
                if (vectorEntries != null) {
                    for (MemoryEntry entry : vectorEntries) {
                        if (!matchesOptions(userId, entry, opts) || candidates.containsKey(entry.id())) {
                            continue;
                        }
                        vectorHits++;
                        candidates.put(entry.id(), new Candidate(entry, vectorHits, 0));
                    }
                }
            } catch (Exception e) {
                log.warn("[MEMORY-SEARCH] vector retrieval failed for user {}: {}", userId, e.getMessage());
            }
        }

        // Keyword recall is always merged with vector recall, regardless of how many vector
        // hits we already have; otherwise a highly relevant low-priority memory can be pushed
        // out of topK by old high-importance entries.
        if (!tokens.isEmpty()) {
            try {
                int keywordLimit = Math.min(MAX_KEYWORD_CANDIDATES, Math.max(topK * 8, 50));
                List<String> likeTokens = tokens.stream()
                        .map(MemoryService::sanitizeAndEscapeLikeToken)
                        .filter(token -> !token.isEmpty())
                        .toList();
                List<MemoryEntity> keywordEntities = likeTokens.isEmpty() ? null
                        : memoryMapper.searchByTokens(userId, likeTokens, keywordLimit);
                if (keywordEntities != null) {
                    for (MemoryEntity entity : keywordEntities) {
                        MemoryEntry entry = entity.toEntry();
                        if (!matchesOptions(userId, entry, opts)) {
                            continue;
                        }
                        int matched = countTokenMatches(entry, tokens);
                        if (matched <= 0) {
                            continue;
                        }
                        keywordHits++;
                        Candidate existing = candidates.get(entry.id());
                        if (existing != null) {
                            existing.keywordMatches = matched;
                        } else {
                            candidates.put(entry.id(), new Candidate(entry, 0, matched));
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("[MEMORY-SEARCH] keyword recall failed for user {}: {}", userId, e.getMessage());
            }
        }

        Instant now = Instant.now();
        List<Candidate> ranked = new ArrayList<>(candidates.values());
        for (Candidate candidate : ranked) {
            candidate.score = score(candidate, now);
        }
        ranked.sort(Comparator
                .comparingDouble((Candidate c) -> c.score).reversed()
                .thenComparing((Candidate c) -> c.entry, priorityComparator()));
        if (ranked.size() > topK) {
            ranked = new ArrayList<>(ranked.subList(0, topK));
        }
        List<MemoryEntry> results = new ArrayList<>(ranked.size());
        for (Candidate candidate : ranked) {
            results.add(candidate.entry);
        }

        // Best-effort access tracking; never block a search because of an audit update failure.
        LocalDateTime nowLdt = toLocal(now);
        for (MemoryEntry entry : results) {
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
        log.info("[MEMORY-SEARCH] userId={} query='{}' strategy={} tokens={} vectorHits={} keywordHits={} "
                        + "candidates={} returned={}",
                userId, truncate(q, 50), strategy, tokens.size(), vectorHits, keywordHits,
                candidates.size(), results.size());
        if (log.isDebugEnabled()) {
            log.debug("[MEMORY-SEARCH] userId={} returned ids/scores={}", userId,
                    ranked.stream()
                            .map(c -> c.entry.id() + ":" + String.format(Locale.ROOT, "%.3f", c.score))
                            .toList());
        }
        return new MemorySearchResult(results, strategy, candidates.size());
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

    private boolean isSemanticCandidate(MemoryEntry originalEntry, String actor) {
        if (!properties.getMemory().isSemanticDedupeEnabled()) {
            return false;
        }
        if (ACTOR_EVAL.equalsIgnoreCase(actor)) {
            return false;
        }
        if (originalEntry.supersedesId() != null) {
            return false;
        }
        return !MemoryKind.SUMMARY.value().equalsIgnoreCase(
                MemoryKind.normalize(originalEntry.kind(), MemoryKind.FACT));
    }

    /**
     * Look for similar active same-topic memories and merge the incoming entry into one of
     * them instead of inserting a duplicate row. Returns {@code null} to fall back to insert
     * (disabled, no candidates, LLM says ADD, timeout/error — never loses new data).
     */
    private MemoryEntry trySemanticDedupe(Long userId, MemoryEntry incoming,
                                          String actor, String sessionId,
                                          String reason, Instant now) {
        HarnessProperties.Memory cfg = properties.getMemory();
        int topK = cfg.getSemanticDedupeTopK() > 0 ? cfg.getSemanticDedupeTopK() : 5;
        Set<String> profileCategories = MemoryProfileRules.profileCategories(properties);
        List<MemoryEntry> similar;
        try {
            similar = memoryVectorService.findSimilar(userId, incoming.content(), topK,
                    cfg.getSemanticDedupeSimilarityThreshold());
        } catch (Exception e) {
            log.warn("[MEMORY-SAVE] semantic candidate recall failed for user {}: {}", userId, e.getMessage());
            return null;
        }
        if (similar == null || similar.isEmpty()) {
            return null;
        }
        List<MemoryEntry> candidates = new ArrayList<>();
        for (MemoryEntry candidate : similar) {
            if (candidate == null || candidate.id() == null || candidate.id().isBlank()
                    || candidate.id().equals(incoming.id())) {
                continue;
            }
            if (!candidate.isActive()
                    || candidate.content() == null || candidate.content().isBlank()) {
                continue;
            }
            if (candidate.scopeId() != null && !candidate.scopeId().isBlank()
                    && !String.valueOf(userId).equals(candidate.scopeId())) {
                continue;
            }
            if (MemoryKind.SUMMARY.value().equalsIgnoreCase(
                    MemoryKind.normalize(candidate.kind(), MemoryKind.FACT))) {
                continue;
            }
            if (sanitizer.containsSecret(candidate.content())) {
                continue;
            }
            if (!MemoryProfileRules.isSameTopic(candidate, incoming, profileCategories)) {
                continue;
            }
            candidates.add(candidate);
        }
        if (candidates.isEmpty()) {
            return null;
        }

        // 1) Deterministic containment merge (no LLM call needed).
        for (MemoryEntry target : candidates) {
            if (!MemoryTextMatcher.containsEither(target.content(), incoming.content())) {
                continue;
            }
            String mergedContent = MemoryTextMatcher.richerContent(target.content(), incoming.content());
            String category = mergeCategory(target.category(), incoming.category());
            String kind = mergeKind(target.kind(), incoming.kind());
            int importance = Math.max(importanceOf(target), importanceOf(incoming));
            try {
                return applySemanticUpdate(userId, target, incoming, mergedContent, category, kind,
                        importance, actor, sessionId,
                        "semantic_dedupe_containment" + reasonSuffix(reason), now);
            } catch (Exception e) {
                log.warn("[MEMORY-SAVE] semantic containment merge failed for {}: {}",
                        target.id(), e.getMessage());
                return null;
            }
        }

        // 2) Optional LLM merge decision (bounded timeout, degrades to ADD on any failure).
        if (!cfg.isSemanticDedupeLlmEnabled() || mergeAdvisor == null) {
            return null;
        }
        Optional<MergeDecision> decisionOpt;
        try {
            decisionOpt = mergeAdvisor.decide(candidates, incoming);
        } catch (Exception e) {
            log.warn("[MEMORY-SAVE] semantic merge advisor failed: {}", e.getMessage());
            return null;
        }
        if (decisionOpt == null || decisionOpt.isEmpty()) {
            return null;
        }
        MergeDecision decision = decisionOpt.get();
        if (decision.action() == null
                || MergeDecision.ACTION_ADD.equalsIgnoreCase(decision.action())) {
            return null;
        }
        MemoryEntry target = null;
        for (MemoryEntry candidate : candidates) {
            if (candidate.id().equals(decision.targetId())) {
                target = candidate;
                break;
            }
        }
        if (target == null) {
            log.warn("[MEMORY-SAVE] semantic decision targetId not in candidates, fallback ADD");
            return null;
        }
        try {
            if (MergeDecision.ACTION_SKIP.equalsIgnoreCase(decision.action())) {
                int importance = Math.max(importanceOf(target), importanceOf(incoming));
                return applySemanticUpdate(userId, target, incoming, target.content(),
                        target.category(), target.kind(), importance, actor, sessionId,
                        "semantic_dedupe_skip" + reasonSuffix(decision.reason() != null
                                ? decision.reason() : reason), now);
            }
            String mergedContent = decision.mergedContent() != null && !decision.mergedContent().isBlank()
                    ? decision.mergedContent() : incoming.content();
            MemorySanitizer.SanitizeResult sanitized = sanitizer.sanitizeOrReject(mergedContent);
            if (!sanitized.accepted()) {
                log.warn("[MEMORY-SAVE] semantic merged content rejected ({}), fallback ADD",
                        sanitized.reason());
                return null;
            }
            String category = decision.category() != null && !decision.category().isBlank()
                    ? decision.category().trim() : target.category();
            String kind = decision.kind() != null && !decision.kind().isBlank()
                    ? MemoryKind.normalize(decision.kind(), MemoryKind.FACT) : target.kind();
            int importance = decision.importance() != null
                    ? MemoryEntry.clampImportance(decision.importance())
                    : Math.max(importanceOf(target), importanceOf(incoming));
            String mergeReason = decision.reason() != null && !decision.reason().isBlank()
                    ? decision.reason() : reason;
            return applySemanticUpdate(userId, target, incoming, sanitized.normalizedContent(),
                    category, kind, importance, actor, sessionId,
                    "semantic_merge" + reasonSuffix(mergeReason), now);
        } catch (Exception e) {
            log.warn("[MEMORY-SAVE] semantic merge failed for {}: {}", target.id(), e.getMessage());
            return null;
        }
    }

    private MemoryEntry applySemanticUpdate(Long userId, MemoryEntry target, MemoryEntry incoming,
                                            String content, String category, String kind,
                                            int importance, String actor, String sessionId,
                                            String reason, Instant now) {
        String sourceType = moreTrusted(target.sourceType(), incoming.sourceType());
        String sourceRef = target.sourceRef() != null && !target.sourceRef().isBlank()
                ? target.sourceRef() : incoming.sourceRef();
        MemoryEntry merged = new MemoryEntry(
                target.id(),
                category == null || category.isBlank() ? target.category() : category,
                content,
                target.createdAt(),
                now,
                "user",
                String.valueOf(userId),
                MemoryKind.normalize(kind, MemoryKind.FACT),
                MemoryStatus.ACTIVE.value(),
                sourceType,
                sourceRef,
                MemoryEntry.clampImportance(importance),
                Boolean.TRUE.equals(target.verified()) || Boolean.TRUE.equals(incoming.verified()),
                maxConfidence(target.confidence(), incoming.confidence()),
                target.supersedesId(),
                sanitizer.hash(content),
                target.accessCount(),
                target.lastAccessedAt(),
                target.validFrom() != null ? target.validFrom() : now,
                null,
                null
        );
        MemoryEntry before = target;
        memoryMapper.updateById(MemoryEntity.from(userId, merged));
        writeHistory(userId, merged.id(), MemoryHistoryEntry.ACTION_UPDATE, before, merged,
                actor, sessionId, reason, true);
        syncVector(userId, merged);
        log.info("[MEMORY-SAVE] userId={} id={} action=semantic-merge category={} kind={} "
                        + "importance={} actor={} reason={}",
                userId, merged.id(), merged.category(), merged.kind(), merged.importance(), actor, reason);
        return merged;
    }

    private static int importanceOf(MemoryEntry entry) {
        return entry == null || entry.importance() == null ? 0 : entry.importance();
    }

    private static String reasonSuffix(String reason) {
        return reason == null || reason.isBlank() ? "" : ": " + reason;
    }

    private static String mergeCategory(String base, String incoming) {
        String category = base;
        if ((category == null || category.isBlank() || "general".equalsIgnoreCase(category))
                && incoming != null && !incoming.isBlank() && !"general".equalsIgnoreCase(incoming)) {
            category = incoming;
        }
        return category;
    }

    private static String mergeKind(String base, String incoming) {
        String kind = MemoryKind.normalize(base, MemoryKind.FACT);
        if (MemoryKind.FACT.value().equalsIgnoreCase(kind) && incoming != null && !incoming.isBlank()) {
            String normalizedIncoming = MemoryKind.normalize(incoming, MemoryKind.FACT);
            if (!MemoryKind.FACT.value().equalsIgnoreCase(normalizedIncoming)) {
                kind = normalizedIncoming;
            }
        }
        return kind;
    }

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

    /**
     * Extract bounded query tokens for keyword recall:
     * <ul>
     *   <li>Latin/digit runs: {@code [a-z0-9_.-]} with length &gt;= 2 containing at least one
     *       alphanumeric character (pure punctuation is dropped);</li>
     *   <li>CJK runs: overlapping 2-grams (deduplicated, a single CJK char is kept as-is);</li>
     *   <li>{@link #QUERY_STOPWORDS generic/conversational stopwords} are filtered out at
     *       extraction time and never contribute keyword relevance (the query itself is
     *       not modified);</li>
     *   <li>at most {@value #MAX_QUERY_TOKENS} unique tokens in appearance order.</li>
     * </ul>
     * Returning tokens instead of the whole query avoids useless {@code LIKE '%整句%'}
     * predicates that never match Chinese memories.
     */
    static List<String> extractQueryTokens(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        LinkedHashSet<String> tokens = new LinkedHashSet<>();
        Matcher matcher = QUERY_TOKEN_RUN.matcher(query.toLowerCase(Locale.ROOT));
        while (matcher.find() && tokens.size() < MAX_QUERY_TOKENS) {
            String run = matcher.group();
            char first = run.charAt(0);
            boolean cjk = first >= '\u4e00' && first <= '\u9fff';
            if (cjk) {
                if (run.length() == 1) {
                    if (!isQueryStopword(run)) {
                        tokens.add(run);
                    }
                } else {
                    for (int i = 0; i + 2 <= run.length() && tokens.size() < MAX_QUERY_TOKENS; i++) {
                        String token = run.substring(i, i + 2);
                        if (!isQueryStopword(token)) {
                            tokens.add(token);
                        }
                    }
                }
            } else if (run.length() >= 2 && containsAlphanumeric(run)) {
                String token = run.length() > MAX_TOKEN_LENGTH
                        ? run.substring(0, MAX_TOKEN_LENGTH) : run;
                if (!isQueryStopword(token)) {
                    tokens.add(token);
                }
            }
        }
        return tokens.stream().limit(MAX_QUERY_TOKENS).toList();
    }

    private static boolean isQueryStopword(String token) {
        return token != null && QUERY_STOPWORDS.contains(token.toLowerCase(Locale.ROOT));
    }

    /**
     * Character whitelist + LIKE wildcard escaping for a keyword token: only Latin letters,
     * digits, {@code . _ -} and CJK chars survive; {@code _} (and defensively {@code %}/{@code \})
     * is escaped so a token can never broaden the SQL LIKE pattern or inject syntax.
     */
    static String sanitizeAndEscapeLikeToken(String token) {
        if (token == null || token.isEmpty()) {
            return "";
        }
        StringBuilder safe = new StringBuilder(token.length());
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '-' || c == '_' || (c >= '\u4e00' && c <= '\u9fff')) {
                safe.append(c);
            }
        }
        if (safe.isEmpty()) {
            return "";
        }
        return safe.toString()
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    private static boolean containsAlphanumeric(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
                return true;
            }
        }
        return false;
    }

    private static int countTokenMatches(MemoryEntry entry, List<String> tokens) {
        if (entry == null || tokens == null || tokens.isEmpty()) {
            return 0;
        }
        String content = entry.content() == null ? "" : entry.content().toLowerCase(Locale.ROOT);
        String category = entry.category() == null ? "" : entry.category().toLowerCase(Locale.ROOT);
        String kind = entry.kind() == null ? "" : entry.kind().toLowerCase(Locale.ROOT);
        int matched = 0;
        for (String token : tokens) {
            if (token == null || token.isEmpty()) {
                continue;
            }
            if (content.contains(token) || category.contains(token) || kind.contains(token)) {
                matched++;
            }
        }
        return matched;
    }

    /**
     * Composite relevance score:
     * {@code keywordMatches * K1 + vectorRankScore (1/(rrfK + rank)) + priorityBoost},
     * where priorityBoost = verified(+0.15) + importance*0.03 + user_stated(+0.05)
     * + tiny recency term (max +0.05).
     */
    private static double score(Candidate candidate, Instant now) {
        MemoryEntry entry = candidate.entry;
        double score = candidate.keywordMatches * KEYWORD_SCORE_WEIGHT;
        if (candidate.vectorRank > 0) {
            score += 1.0 / (VECTOR_RRF_K + candidate.vectorRank);
        }
        if (Boolean.TRUE.equals(entry.verified())) {
            score += VERIFIED_BOOST;
        }
        int importance = entry.importance() == null ? 0 : entry.importance();
        score += importance * IMPORTANCE_BOOST;
        String sourceType = MemorySourceType.normalize(entry.sourceType(), MemorySourceType.USER_STATED);
        if (MemorySourceType.USER_STATED.value().equalsIgnoreCase(sourceType)) {
            score += USER_STATED_BOOST;
        }
        Instant ts = entry.updatedAt() != null ? entry.updatedAt() : entry.createdAt();
        if (ts != null) {
            double ageDays = Math.max(0.0, Duration.between(ts, now).toMillis() / 86_400_000.0);
            score += RECENCY_BOOST_MAX * Math.exp(-ageDays / RECENCY_HALF_LIFE_DAYS);
        }
        return score;
    }

    private static Comparator<MemoryEntry> priorityComparator() {
        return Comparator
                .comparing((MemoryEntry e) -> Boolean.TRUE.equals(e.verified()), Comparator.reverseOrder())
                .thenComparing(e -> e.importance() == null ? 0 : e.importance(), Comparator.reverseOrder())
                .thenComparing(e -> e.updatedAt() == null ? Instant.EPOCH : e.updatedAt(), Comparator.reverseOrder())
                .thenComparing(e -> e.createdAt() == null ? Instant.EPOCH : e.createdAt(), Comparator.reverseOrder())
                .thenComparing(e -> e.id() == null ? "" : e.id());
    }

    private static final class Candidate {
        final MemoryEntry entry;
        final int vectorRank;
        int keywordMatches;
        double score;

        Candidate(MemoryEntry entry, int vectorRank, int keywordMatches) {
            this.entry = entry;
            this.vectorRank = vectorRank;
            this.keywordMatches = keywordMatches;
        }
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
