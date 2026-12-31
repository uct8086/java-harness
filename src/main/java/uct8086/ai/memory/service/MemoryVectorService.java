package uct8086.ai.memory.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.vector.FilteredVectorStore;
import uct8086.ai.vector.PgDerivedVectorStore;
import uct8086.ai.vector.VectorIndexSettings;
import uct8086.ai.vector.VectorQueryFilter;
import uct8086.ai.vector.VectorStoreControl;
import uct8086.ai.vector.VectorUpsertResult;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.model.MemoryStatus;
import uct8086.ai.memory.persistence.MemoryEntity;
import uct8086.ai.memory.persistence.MemoryMapper;

/**
 * Bridges MySQL ({@link MemoryEntity}, truth source) and the pgvector {@link VectorStore}
 * (optional similarity index) so memories can be retrieved by relevance.
 *
 * <p>Documents carry metadata:
 * <ul>
 *   <li>{@code type=memory} — distinguishes memories from knowledge-base documents</li>
 *   <li>{@code userId} — per-user isolation</li>
 *   <li>{@code memoryId} — back-reference to the MySQL row</li>
 *   <li>{@code category}, {@code kind}, {@code status}, {@code scopeType}, {@code scopeId}</li>
 * </ul>
 *
 * <p>Search filters metadata in code (provider-independent) and then hydrates each hit from
 * MySQL, so callers receive full {@link MemoryEntry} records (including createdAt/updatedAt)
 * and deleted/superseded rows never leak through a stale vector index. All vector operations
 * degrade gracefully when pgvector is unavailable or errors.
 */
@Component
public class MemoryVectorService {

    private static final Logger log = LoggerFactory.getLogger(MemoryVectorService.class);

    public static final String METADATA_TYPE = "type";
    public static final String METADATA_TYPE_MEMORY = "memory";
    public static final String METADATA_USER_ID = "userId";
    public static final String METADATA_MEMORY_ID = "memoryId";
    public static final String METADATA_CATEGORY = "category";
    public static final String METADATA_KIND = "kind";
    public static final String METADATA_STATUS = "status";
    public static final String METADATA_SCOPE_TYPE = "scopeType";
    public static final String METADATA_SCOPE_ID = "scopeId";
    public static final String METADATA_CONTENT_HASH = "contentHash";

    /** Upper bound for the number of documents fetched from pgvector per search. */
    static final int MAX_FETCH_TOP_K = 100;

    /** Existing memory vector ids for one user (derived index table, user-scoped). */
    public static final String EXISTING_MEMORY_IDS_SQL =
            "SELECT DISTINCT source_id FROM public.harness_vector_index "
                    + "WHERE source_type = 'memory' "
                    + "AND user_id = CAST(? AS BIGINT)";

    private final MemoryMapper memoryMapper;

    @Autowired(required = false)
    @Qualifier("harnessVectorStore")
    private VectorStore vectorStore;

    @Autowired(required = false)
    @Qualifier("pgVectorJdbcTemplate")
    private JdbcTemplate pgVectorJdbcTemplate;

    @Autowired(required = false)
    private HarnessProperties properties;

    public MemoryVectorService(MemoryMapper memoryMapper) {
        this.memoryMapper = memoryMapper;
    }

    /**
     * Index (upsert by stable document id = memory id) a memory into the vector store.
     */
    public void index(Long userId, MemoryEntry entry) {
        tryIndex(userId, entry);
    }

    /**
     * Index/upsert one memory and return detailed counts. Unchanged rows (same content
     * hash/model/dimensions) are skipped unless {@code force} is true; disabled index is a
     * successful no-op.
     */
    public VectorUpsertResult indexWithResult(Long userId, MemoryEntry entry, boolean force) {
        if (entry == null || entry.id() == null || entry.id().isBlank()
                || entry.content() == null || entry.content().isBlank()) {
            return VectorUpsertResult.failure(1, "invalid memory entry");
        }
        if (vectorStore == null) {
            log.warn("Vector store unavailable; memory not indexed: {}", entry.id());
            return VectorUpsertResult.failure(1, "vector store unavailable");
        }
        if (vectorStore instanceof VectorStoreControl control && !control.isEnabled()) {
            log.info("[MEMORY-INDEX] vector index disabled; memory not indexed: {}", entry.id());
            return VectorUpsertResult.ok(0, 1);
        }
        try {
            Map<String, Object> metadata = new HashMap<>();
            metadata.put(METADATA_TYPE, METADATA_TYPE_MEMORY);
            metadata.put(METADATA_USER_ID, userId);
            metadata.put(METADATA_MEMORY_ID, entry.id());
            metadata.put(METADATA_CATEGORY, entry.category());
            metadata.put(METADATA_KIND, entry.kind());
            metadata.put(METADATA_STATUS, entry.status());
            metadata.put(METADATA_SCOPE_TYPE, entry.scopeType());
            metadata.put(METADATA_SCOPE_ID, entry.scopeId());
            if (entry.contentHash() != null && !entry.contentHash().isBlank()) {
                metadata.put(METADATA_CONTENT_HASH, entry.contentHash());
            }
            Document doc = new Document(entry.id(), entry.content(), metadata);
            VectorUpsertResult result;
            if (vectorStore instanceof PgDerivedVectorStore derived) {
                result = derived.upsert(List.of(doc), force);
            } else {
                vectorStore.add(List.of(doc));
                result = VectorUpsertResult.ok(1, 0);
            }
            log.info("[MEMORY-INDEX] indexed={} skipped={} failed={} memory id={} category={} kind={} userId={}",
                    result.indexed(), result.skipped(), result.failed(),
                    entry.id(), entry.category(), entry.kind(), userId);
            return result;
        } catch (Exception e) {
            log.warn("Failed to index memory {} for user {}", entry.id(), userId, e);
            return VectorUpsertResult.failure(1, e.getMessage());
        }
    }

    private boolean tryIndex(Long userId, MemoryEntry entry) {
        return indexWithResult(userId, entry, false).success();
    }

    /**
     * Backfill missing pgvector entries for a user's active memories. Reindexes only active
     * rows (correct owner/scope) that are absent from {@code public.vector_store}; existing
     * vectors are discovered via {@code pgVectorJdbcTemplate} scoped to the user.
     *
     * <p>Degrades gracefully: pgvector/JdbcTemplate unavailable, query failure, or individual
     * index failure are logged and skipped without throwing (returns the number successfully
     * indexed).
     */
    public int reindexMissingVectors(Long userId) {
        if (userId == null) {
            return 0;
        }
        List<MemoryEntity> active;
        try {
            active = memoryMapper.findActiveByUserIdOrderByPriority(userId);
        } catch (Exception e) {
            log.warn("[MEMORY-INDEX] reindex failed to load active memories for userId={}: {}",
                    userId, e.getMessage());
            return 0;
        }
        if (active == null || active.isEmpty()) {
            return 0;
        }
        List<MemoryEntry> entries = active.stream()
                .filter(java.util.Objects::nonNull)
                .map(MemoryEntity::toEntry)
                .toList();
        return reindexMissingVectors(userId, entries);
    }

    /**
     * Backfill variant accepting the already loaded active entries (used by maintenance).
     */
    public int reindexMissingVectors(Long userId, List<MemoryEntry> activeEntries) {
        if (userId == null || activeEntries == null || activeEntries.isEmpty()) {
            return 0;
        }
        if (vectorStore == null) {
            log.warn("[MEMORY-INDEX] pgvector unavailable, skip vector backfill (userId={})", userId);
            return 0;
        }
        if (vectorStore instanceof VectorStoreControl control && !control.isAvailable()) {
            log.warn("[MEMORY-INDEX] vector index disabled/unavailable, skip vector backfill (userId={})", userId);
            return 0;
        }
        if (pgVectorJdbcTemplate == null) {
            log.warn("[MEMORY-INDEX] pgVectorJdbcTemplate unavailable, skip vector backfill (userId={})", userId);
            return 0;
        }
        String userIdStr = String.valueOf(userId);
        Set<String> existingIds = new HashSet<>();
        try {
            List<String> rows;
            if (properties != null) {
                String sql = "SELECT DISTINCT source_id FROM "
                        + VectorIndexSettings.fullTable(properties)
                        + " WHERE source_type = 'memory' AND user_id = CAST(? AS BIGINT)"
                        + " AND embedding_model = ? AND dimensions = ?";
                rows = pgVectorJdbcTemplate.queryForList(sql, String.class, userIdStr,
                        VectorIndexSettings.embeddingModel(properties),
                        VectorIndexSettings.dimensions(properties));
            } else {
                rows = pgVectorJdbcTemplate.queryForList(
                        EXISTING_MEMORY_IDS_SQL, String.class, userIdStr);
            }
            if (rows != null) {
                for (String id : rows) {
                    if (id != null && !id.isBlank()) {
                        existingIds.add(id);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[MEMORY-INDEX] failed to query existing vectors for userId={}, skip backfill: {}",
                    userId, e.getMessage());
            return 0;
        }
        int activeCount = 0;
        int missing = 0;
        int indexed = 0;
        for (MemoryEntry entry : activeEntries) {
            if (entry == null || entry.id() == null || entry.id().isBlank()
                    || !entry.isActive() || entry.content() == null || entry.content().isBlank()) {
                continue;
            }
            if (entry.scopeId() != null && !entry.scopeId().isBlank()
                    && !userIdStr.equals(entry.scopeId())) {
                continue;
            }
            activeCount++;
            if (existingIds.contains(entry.id())) {
                continue;
            }
            missing++;
            if (tryIndex(userId, entry)) {
                indexed++;
            }
        }
        log.info("[MEMORY-INDEX] reindex userId={} active={} existingInVector={} missing={} indexed={}",
                userId, activeCount, existingIds.size(), missing, indexed);
        return indexed;
    }

    /**
     * Remove a memory from the vector index. Document id equals the memory id, so the
     * standard {@code delete(List<String>)} API is sufficient; failures are logged and
     * swallowed (the MySQL soft-delete remains authoritative).
     */
    public void delete(Long userId, String memoryId) {
        if (memoryId == null || memoryId.isBlank()) {
            return;
        }
        if (vectorStore == null) {
            log.warn("Vector store unavailable; memory not removed from index: {}", memoryId);
            return;
        }
        if (vectorStore instanceof VectorStoreControl control && !control.isEnabled()) {
            log.info("[MEMORY-INDEX] vector index disabled; memory not removed from index: {}", memoryId);
            return;
        }
        try {
            vectorStore.delete(List.of(memoryId));
            log.info("[MEMORY-INDEX] Deleted memory id={} userId={} from pgvector", memoryId, userId);
        } catch (Exception e) {
            log.warn("Failed to delete memory {} for user {} from vector store", memoryId, userId, e);
        }
    }

    /**
     * Retrieve top-K memories relevant to the query for a given user.
     *
     * <p>Uses vector similarity recall, filters by {@code type=memory}, {@code userId},
     * active status and user scope in code, then hydrates from MySQL (truth source).
     */
    public List<MemoryEntry> search(Long userId, String query, int topK) {
        return searchInternal(userId, query, topK, null);
    }

    /**
     * Recall active memories semantically similar to {@code content} for semantic dedupe /
     * merge. Uses pgvector similarity with {@code similarityThreshold} (clamped to 0..1) and
     * returns up to {@code topK} hydrated active rows for the user, ordered by similarity.
     *
     * <p>Degrades to an empty list when pgvector is unavailable, the embedding call fails, or
     * the threshold/topK is invalid; never throws.
     */
    public List<MemoryEntry> findSimilar(Long userId, String content, int topK, double similarityThreshold) {
        if (content == null || content.isBlank() || topK <= 0) {
            return List.of();
        }
        double threshold = Double.isNaN(similarityThreshold) ? 0.0
                : Math.max(0.0, Math.min(1.0, similarityThreshold));
        if (vectorStore == null) {
            log.warn("[MEMORY-SIMILAR] pgvector unavailable, skip similarity recall (userId={})", userId);
            return List.of();
        }
        return searchInternal(userId, content, topK, threshold);
    }

    private List<MemoryEntry> searchInternal(Long userId, String query, int topK, Double similarityThreshold) {
        if (vectorStore == null) {
            log.warn("[MEMORY-SEARCH] pgvector unavailable, skip memory retrieval (userId={})", userId);
            return List.of();
        }
        if (vectorStore instanceof VectorStoreControl control && !control.isEnabled()) {
            log.debug("[MEMORY-SEARCH] vector index disabled, skip memory retrieval (userId={})", userId);
            return List.of();
        }
        if (query == null || query.isBlank() || topK <= 0) {
            return List.of();
        }
        try {
            // Fetch more than needed, then filter by type + userId + status/scope in code.
            // Bound the pgvector query to avoid oversized fetches for large candidateK values.
            int fetchTopK = Math.min(MAX_FETCH_TOP_K, Math.max(topK * 5, 20));
            SearchRequest request = similarityThreshold == null
                    ? SearchRequest.builder().query(query).topK(fetchTopK).build()
                    : SearchRequest.builder().query(query).topK(fetchTopK)
                            .similarityThreshold(similarityThreshold).build();
            List<Document> docs = vectorStore instanceof FilteredVectorStore filtered
                    ? filtered.similaritySearch(request, VectorQueryFilter.memory(userId))
                    : vectorStore.similaritySearch(request);
            if (docs == null) {
                docs = List.of();
            }
            long total = docs.size();
            String userIdStr = String.valueOf(userId);

            long memoryDocs = 0;
            long sameUserDocs = 0;
            Map<String, MemoryEntry> results = new LinkedHashMap<>();
            for (Document d : docs) {
                Map<String, Object> md = d.getMetadata();
                if (!METADATA_TYPE_MEMORY.equals(md.get(METADATA_TYPE))) {
                    continue;
                }
                memoryDocs++;
                if (!userIdStr.equals(String.valueOf(md.get(METADATA_USER_ID)))) {
                    continue;
                }
                sameUserDocs++;
                if (!passesStatusAndScope(md, userIdStr)) {
                    continue;
                }
                String memoryId = md.get(METADATA_MEMORY_ID) != null
                        ? String.valueOf(md.get(METADATA_MEMORY_ID))
                        : d.getId();
                if (memoryId == null || memoryId.isBlank() || results.containsKey(memoryId)) {
                    continue;
                }
                MemoryEntry entry = hydrate(userId, memoryId, d, md);
                if (entry != null) {
                    results.put(memoryId, entry);
                }
                if (results.size() >= topK) {
                    break;
                }
            }

            List<MemoryEntry> result = new ArrayList<>(results.values());
            log.info("[MEMORY-SEARCH] userId={} query='{}' pgvector 返回 {} 条(其中 memory 类型 {} 条, 本用户 {} 条), 最终命中 {} 条",
                    userId, truncate(query, 50), total, memoryDocs, sameUserDocs, result.size());
            return result;
        } catch (Exception e) {
            log.warn("[MEMORY-SEARCH] vector search failed for user {}: {}", userId, e.getMessage());
            return List.of();
        }
    }

    private static boolean passesStatusAndScope(Map<String, Object> md, String userIdStr) {
        Object status = md.get(METADATA_STATUS);
        if (status != null && !MemoryStatus.ACTIVE.value().equalsIgnoreCase(String.valueOf(status))) {
            return false;
        }
        Object scopeType = md.get(METADATA_SCOPE_TYPE);
        if (scopeType != null) {
            if (!"user".equalsIgnoreCase(String.valueOf(scopeType))) {
                return false;
            }
            Object scopeId = md.get(METADATA_SCOPE_ID);
            if (scopeId != null && !userIdStr.equals(String.valueOf(scopeId))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Hydrate the full entry from MySQL. Legacy index entries without a DB row are dropped
     * when a mapper is present (MySQL is the truth source); when no mapper is configured
     * (e.g. isolated legacy callers) fall back to metadata.
     */
    private MemoryEntry hydrate(Long userId, String memoryId, Document doc, Map<String, Object> md) {
        if (memoryMapper != null) {
            MemoryEntity entity = memoryMapper.selectById(memoryId);
            if (entity == null) {
                return null;
            }
            if (entity.getUserId() != null && !userId.equals(entity.getUserId())) {
                return null;
            }
            if (entity.getDeletedAt() != null
                    || !MemoryStatus.ACTIVE.value().equals(MemoryStatus.from(entity.getStatus()).value())) {
                return null;
            }
            return entity.toEntry();
        }
        return new MemoryEntry(
                memoryId,
                String.valueOf(md.getOrDefault(METADATA_CATEGORY, "general")),
                doc.getText(),
                null,
                null);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    public boolean isAvailable() {
        return vectorStore != null
                && (!(vectorStore instanceof VectorStoreControl control) || control.isAvailable());
    }
}
