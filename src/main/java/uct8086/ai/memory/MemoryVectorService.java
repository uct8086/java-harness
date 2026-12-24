package uct8086.ai.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    /** Upper bound for the number of documents fetched from pgvector per search. */
    static final int MAX_FETCH_TOP_K = 100;

    private final MemoryMapper memoryMapper;

    @Autowired(required = false)
    @Qualifier("pgVectorStore")
    private VectorStore vectorStore;

    public MemoryVectorService(MemoryMapper memoryMapper) {
        this.memoryMapper = memoryMapper;
    }

    /**
     * Index (upsert by stable document id = memory id) a memory into the vector store.
     */
    public void index(Long userId, MemoryEntry entry) {
        if (entry == null || entry.id() == null || entry.content() == null || entry.content().isBlank()) {
            return;
        }
        if (vectorStore == null) {
            log.warn("Vector store unavailable; memory not indexed: {}", entry.id());
            return;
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
            Document doc = new Document(entry.id(), entry.content(), metadata);
            vectorStore.add(List.of(doc));
            log.info("[MEMORY-INDEX] Indexed memory id={} category={} kind={} userId={} into pgvector",
                    entry.id(), entry.category(), entry.kind(), userId);
        } catch (Exception e) {
            log.warn("Failed to index memory {} for user {}", entry.id(), userId, e);
        }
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
        if (vectorStore == null) {
            log.warn("[MEMORY-SEARCH] pgvector unavailable, skip memory retrieval (userId={})", userId);
            return List.of();
        }
        if (query == null || query.isBlank() || topK <= 0) {
            return List.of();
        }
        try {
            // Fetch more than needed, then filter by type + userId + status/scope in code.
            // Bound the pgvector query to avoid oversized fetches for large candidateK values.
            int fetchTopK = Math.min(MAX_FETCH_TOP_K, Math.max(topK * 5, 20));
            List<Document> docs = vectorStore.similaritySearch(
                    SearchRequest.builder().query(query).topK(fetchTopK).build());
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
        return vectorStore != null;
    }
}
