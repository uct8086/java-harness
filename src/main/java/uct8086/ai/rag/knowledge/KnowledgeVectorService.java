package uct8086.ai.rag.knowledge;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import uct8086.ai.vector.FilteredVectorStore;
import uct8086.ai.vector.PgDerivedVectorStore;
import uct8086.ai.vector.VectorIndexSettings;
import uct8086.ai.vector.VectorQueryFilter;
import uct8086.ai.vector.VectorStoreControl;
import uct8086.ai.vector.VectorUpsertResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import uct8086.ai.rag.persistence.KnowledgeChunkEntity;
import uct8086.ai.rag.persistence.KnowledgeDocumentEntity;

/**
 * Thin wrapper around the derived {@code harnessVectorStore} pgvector bean.
 *
 * <p>Only whitelisted metadata keys are written ({@code type=knowledge}, documentId,
 * chunkId, ownerUserId (string), visibility, collection, status, chunkIndex, title).
 * Every vector operation degrades gracefully (logs a warning and returns false/empty)
 * when pgvector is unavailable or throws, so ingestion/search never fails hard because
 * of the optional vector index (MySQL remains the truth source).
 *
 * <p>PostgreSQL stores only derived embedding vectors and index/filter columns; chunk
 * content is never persisted there and hits are always hydrated back from MySQL.
 */
@Component
public class KnowledgeVectorService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeVectorService.class);

    public static final String METADATA_TYPE = "type";
    public static final String METADATA_TYPE_KNOWLEDGE = "knowledge";
    public static final String METADATA_DOCUMENT_ID = "documentId";
    public static final String METADATA_CHUNK_ID = "chunkId";
    public static final String METADATA_OWNER_USER_ID = "ownerUserId";
    public static final String METADATA_VISIBILITY = "visibility";
    public static final String METADATA_COLLECTION = "collection";
    public static final String METADATA_STATUS = "status";
    public static final String METADATA_CHUNK_INDEX = "chunkIndex";
    public static final String METADATA_TITLE = "title";
    public static final String METADATA_CONTENT_HASH = "contentHash";
    public static final String METADATA_VERSION = "version";
    public static final String METADATA_EMBEDDING_MODEL = "embeddingModel";
    public static final String METADATA_EMBEDDING_VERSION = "embeddingVersion";

    /** Metadata keys allowed to be written to the vector store. */
    public static final List<String> ALLOWED_METADATA_KEYS = List.of(
            METADATA_TYPE, METADATA_DOCUMENT_ID, METADATA_CHUNK_ID, METADATA_OWNER_USER_ID,
            METADATA_VISIBILITY, METADATA_COLLECTION, METADATA_STATUS, METADATA_CHUNK_INDEX,
            METADATA_TITLE, METADATA_CONTENT_HASH, METADATA_VERSION,
            METADATA_EMBEDDING_MODEL, METADATA_EMBEDDING_VERSION);

    @Autowired(required = false)
    @Qualifier("harnessVectorStore")
    private VectorStore knowledgeVectorStore;

    public boolean isAvailable() {
        return knowledgeVectorStore != null
                && (!(knowledgeVectorStore instanceof VectorStoreControl control) || control.isAvailable());
    }

    /** True when the underlying store supports server-side tenant/collection filters. */
    public boolean supportsServerSideFilters() {
        return knowledgeVectorStore instanceof FilteredVectorStore;
    }

    public VectorStore getVectorStore() {
        return knowledgeVectorStore;
    }

    public void setVectorStore(VectorStore vectorStore) {
        this.knowledgeVectorStore = vectorStore;
    }

    /** A vector recall match. */
    public record VectorHit(String chunkId, String documentId, double score,
                            Map<String, Object> metadata, String content) {
        public VectorHit {
            metadata = metadata == null ? Map.of() : metadata;
        }
    }

    /**
     * Upsert (by chunk UUID id) all child chunks of a document into the knowledge vector
     * table. Returns {@code true} when indexed (or nothing to index); {@code false} when
     * the vector store is unavailable or throws.
     */
    public boolean index(KnowledgeDocumentEntity document, List<KnowledgeChunkEntity> chunks) {
        return indexWithResult(document, chunks, false).success();
    }

    /**
     * Index/upsert child chunks and return detailed counts. Unchanged chunks (same
     * content hash/model/dimensions) are skipped without re-embedding unless {@code force}
     * is true. A disabled vector index is treated as a successful no-op so ingesting
     * knowledge never blocks on a disabled optional index.
     */
    public VectorUpsertResult indexWithResult(KnowledgeDocumentEntity document,
                                               List<KnowledgeChunkEntity> chunks,
                                               boolean force) {
        if (chunks == null || chunks.isEmpty()) {
            return VectorUpsertResult.ok(0, 0);
        }
        if (knowledgeVectorStore == null) {
            log.warn("[KNOWLEDGE-INDEX] knowledgeVectorStore unavailable; {} chunks not indexed (documentId={})",
                    chunks.size(), document != null ? document.getId() : null);
            return VectorUpsertResult.failure(chunks.size(), "knowledgeVectorStore unavailable");
        }
        if (knowledgeVectorStore instanceof VectorStoreControl control && !control.isEnabled()) {
            log.info("[KNOWLEDGE-INDEX] vector index disabled; {} chunks not indexed (documentId={})",
                    chunks.size(), document != null ? document.getId() : null);
            return VectorUpsertResult.ok(0, chunks.size());
        }
        List<Document> documents = new ArrayList<>();
        for (KnowledgeChunkEntity chunk : chunks) {
            if (chunk == null || chunk.getId() == null || chunk.getId().isBlank()
                    || chunk.getContent() == null || chunk.getContent().isBlank()) {
                continue;
            }
            documents.add(new Document(chunk.getId(), chunk.getContent(), buildMetadata(document, chunk)));
        }
        if (documents.isEmpty()) {
            return VectorUpsertResult.ok(0, 0);
        }
        if (knowledgeVectorStore instanceof PgDerivedVectorStore derived) {
            VectorUpsertResult result = derived.upsert(documents, force);
            log.info("[KNOWLEDGE-INDEX] indexed={} skipped={} failed={} chunks (documentId={})",
                    result.indexed(), result.skipped(), result.failed(),
                    document != null ? document.getId() : null);
            return result;
        }
        try {
            knowledgeVectorStore.add(documents);
            log.info("[KNOWLEDGE-INDEX] indexed {} chunks into knowledge vector store (documentId={})",
                    documents.size(), document != null ? document.getId() : null);
            return VectorUpsertResult.ok(documents.size(), 0);
        } catch (Exception e) {
            log.warn("[KNOWLEDGE-INDEX] failed to index {} chunks (documentId={}): {}",
                    chunks.size(), document != null ? document.getId() : null, e.getMessage());
            return VectorUpsertResult.failure(documents.size(), e.getMessage());
        }
    }

    /**
     * Delete chunk vectors by id. Best-effort: returns {@code false} on failure without
     * throwing (orphan vectors are harmless because MySQL hydration drops them).
     */
    public boolean deleteChunks(List<String> chunkIds) {
        if (chunkIds == null || chunkIds.isEmpty()) {
            return true;
        }
        if (knowledgeVectorStore == null) {
            log.warn("[KNOWLEDGE-INDEX] knowledgeVectorStore unavailable; {} vectors not deleted", chunkIds.size());
            return false;
        }
        if (knowledgeVectorStore instanceof VectorStoreControl control && !control.isEnabled()) {
            log.info("[KNOWLEDGE-INDEX] vector index disabled; {} chunk vectors not deleted", chunkIds.size());
            return true;
        }
        try {
            knowledgeVectorStore.delete(chunkIds);
            log.info("[KNOWLEDGE-INDEX] deleted {} chunk vectors", chunkIds.size());
            return true;
        } catch (Exception e) {
            log.warn("[KNOWLEDGE-INDEX] failed to delete {} chunk vectors: {}", chunkIds.size(), e.getMessage());
            return false;
        }
    }

    /**
     * Vector recall over the knowledge table. Returns an empty list when the store is
     * unavailable, the query is blank or the store throws.
     */
    public List<VectorHit> searchByQuery(String query, int topK, double similarityThreshold) {
        return searchByQuery(query, topK, similarityThreshold, null, null, null, false);
    }

    /**
     * Filter-aware vector recall: tenant visibility ({@code visibility='shared' OR
     * owner_user_id=userId}), collection and document filters are pushed into SQL when the
     * underlying store supports it; otherwise falls back to the plain similarity search
     * (callers still hydrate/verify hits against MySQL).
     */
    public List<VectorHit> searchByQuery(String query, int topK, double similarityThreshold,
                                         Long userId, String collection, String documentId) {
        return searchByQuery(query, topK, similarityThreshold, userId, collection, documentId, true);
    }

    private List<VectorHit> searchByQuery(String query, int topK, double similarityThreshold,
                                          Long userId, String collection, String documentId,
                                          boolean filterRequested) {
        if (query == null || query.isBlank() || topK <= 0) {
            return List.of();
        }
        if (knowledgeVectorStore == null) {
            log.debug("[KNOWLEDGE-SEARCH] knowledgeVectorStore unavailable; vector recall skipped");
            return List.of();
        }
        if (knowledgeVectorStore instanceof VectorStoreControl control && !control.isEnabled()) {
            log.debug("[KNOWLEDGE-SEARCH] vector index disabled; vector recall skipped");
            return List.of();
        }
        try {
            double threshold = Math.max(0.0, similarityThreshold);
            SearchRequest request = SearchRequest.builder()
                    .query(query)
                    .topK(topK)
                    .similarityThreshold(threshold)
                    .build();
            List<Document> docs;
            if (knowledgeVectorStore instanceof FilteredVectorStore filtered) {
                VectorQueryFilter filter = filterRequested
                        ? VectorQueryFilter.knowledge(userId, collection, documentId)
                        : VectorQueryFilter.sourceType(VectorIndexSettings.SOURCE_TYPE_KNOWLEDGE);
                docs = filtered.similaritySearch(request, filter);
            } else {
                docs = knowledgeVectorStore.similaritySearch(request);
            }
            if (docs == null || docs.isEmpty()) {
                return List.of();
            }
            List<VectorHit> hits = new ArrayList<>();
            int rank = 0;
            for (Document doc : docs) {
                if (doc == null) {
                    continue;
                }
                Map<String, Object> metadata = doc.getMetadata() == null ? Map.of() : doc.getMetadata();
                if (!METADATA_TYPE_KNOWLEDGE.equals(String.valueOf(metadata.get(METADATA_TYPE)))) {
                    continue;
                }
                String chunkId = metadata.get(METADATA_CHUNK_ID) != null
                        ? String.valueOf(metadata.get(METADATA_CHUNK_ID)) : doc.getId();
                if (chunkId == null || chunkId.isBlank()) {
                    continue;
                }
                String hitDocumentId = metadata.get(METADATA_DOCUMENT_ID) != null
                        ? String.valueOf(metadata.get(METADATA_DOCUMENT_ID)) : null;
                rank++;
                double score = doc.getScore() != null ? doc.getScore() : 1.0 / rank;
                hits.add(new VectorHit(chunkId, hitDocumentId, score, metadata, doc.getText()));
            }
            return hits;
        } catch (Exception e) {
            log.warn("[KNOWLEDGE-SEARCH] vector recall failed: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * Build the whitelisted vector metadata for a child chunk. Unknown keys are never
     * written; {@code ownerUserId} is always stored as a string to avoid JSON numeric
     * type surprises in pgvector metadata filters.
     */
    public static Map<String, Object> buildMetadata(KnowledgeDocumentEntity document,
                                                    KnowledgeChunkEntity chunk) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(METADATA_TYPE, METADATA_TYPE_KNOWLEDGE);
        String documentId = chunk.getDocumentId() != null ? chunk.getDocumentId()
                : (document != null ? document.getId() : null);
        if (documentId != null && !documentId.isBlank()) {
            metadata.put(METADATA_DOCUMENT_ID, documentId);
        }
        if (chunk.getId() != null && !chunk.getId().isBlank()) {
            metadata.put(METADATA_CHUNK_ID, chunk.getId());
        }
        if (document != null && document.getOwnerUserId() != null) {
            metadata.put(METADATA_OWNER_USER_ID, String.valueOf(document.getOwnerUserId()));
        }
        String visibility = document != null && document.getVisibility() != null && !document.getVisibility().isBlank()
                ? document.getVisibility() : "shared";
        metadata.put(METADATA_VISIBILITY, visibility);
        if (document != null && document.getCollection() != null && !document.getCollection().isBlank()) {
            metadata.put(METADATA_COLLECTION, document.getCollection());
        }
        metadata.put(METADATA_STATUS, chunk.getStatus() != null && !chunk.getStatus().isBlank()
                ? chunk.getStatus() : "active");
        if (chunk.getChunkIndex() != null) {
            metadata.put(METADATA_CHUNK_INDEX, chunk.getChunkIndex());
        }
        if (chunk.getContentHash() != null && !chunk.getContentHash().isBlank()) {
            metadata.put(METADATA_CONTENT_HASH, chunk.getContentHash());
        }
        if (document != null && document.getVersion() != null) {
            metadata.put(METADATA_VERSION, document.getVersion());
        }
        if (chunk.getEmbeddingModel() != null && !chunk.getEmbeddingModel().isBlank()) {
            metadata.put(METADATA_EMBEDDING_MODEL, chunk.getEmbeddingModel());
        }
        if (chunk.getEmbeddingVersion() != null && !chunk.getEmbeddingVersion().isBlank()) {
            metadata.put(METADATA_EMBEDDING_VERSION, chunk.getEmbeddingVersion());
        }
        String title = chunk.getTitle() != null && !chunk.getTitle().isBlank()
                ? chunk.getTitle() : (document != null ? document.getTitle() : null);
        if (title != null && !title.isBlank()) {
            metadata.put(METADATA_TITLE, title);
        }
        return metadata;
    }
}
