package uct8086.ai.rag.persistence;

import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/**
 * Data-access facade over the knowledge mappers. Keeps permission-filtered SQL and
 * FULLTEXT/LIKE sparse recall in one place so services can be unit-tested by mocking
 * this repository instead of MyBatis.
 */
@Repository
public class KnowledgeRepository {

    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeChunkMapper chunkMapper;

    public KnowledgeRepository(KnowledgeDocumentMapper documentMapper,
                               KnowledgeChunkMapper chunkMapper) {
        this.documentMapper = documentMapper;
        this.chunkMapper = chunkMapper;
    }

    // ========== Documents ==========

    public void insertDocument(KnowledgeDocumentEntity document) {
        documentMapper.insert(document);
    }

    public void updateDocument(KnowledgeDocumentEntity document) {
        documentMapper.updateById(document);
    }

    public KnowledgeDocumentEntity findDocumentById(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        return documentMapper.selectById(id);
    }

    public KnowledgeDocumentEntity findActiveDuplicate(Long ownerUserId, String contentHash) {
        if (ownerUserId == null || contentHash == null || contentHash.isBlank()) {
            return null;
        }
        return documentMapper.findActiveByOwnerAndHash(ownerUserId, contentHash);
    }

    /**
     * Find any active document (any owner/visibility) with the given content hash.
     * Used by legacy migration idempotency checks where legacy knowledge is shared
     * and must not be re-ingested when the content already exists in MySQL.
     */
    public KnowledgeDocumentEntity findActiveByContentHash(String contentHash) {
        if (contentHash == null || contentHash.isBlank()) {
            return null;
        }
        return documentMapper.findActiveByContentHash(contentHash);
    }

    public KnowledgeDocumentEntity findVisibleDocumentById(Long userId, String id) {
        if (userId == null || id == null || id.isBlank()) {
            return null;
        }
        return documentMapper.findVisibleById(id, userId);
    }

    public List<KnowledgeDocumentEntity> findVisibleDocumentsByIds(Long userId, Collection<String> ids) {
        if (userId == null || ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<KnowledgeDocumentEntity> rows = documentMapper.findVisibleByIds(userId, ids);
        return rows == null ? List.of() : rows;
    }

    public List<KnowledgeDocumentEntity> listVisibleDocuments(Long userId, String collection,
                                                              int offset, int limit) {
        if (userId == null) {
            return List.of();
        }
        List<KnowledgeDocumentEntity> rows = documentMapper.findVisible(userId, collection, limit, offset);
        return rows == null ? List.of() : rows;
    }

    public long countVisibleDocuments(Long userId, String collection) {
        if (userId == null) {
            return 0L;
        }
        return documentMapper.countVisible(userId, collection);
    }

    public int markDocumentDeleted(String id, LocalDateTime now) {
        if (id == null || id.isBlank()) {
            return 0;
        }
        return documentMapper.markDeleted(id, now);
    }

    /** Active documents (owned by the user or legacy owner-less shared) for vector rebuild. */
    public List<KnowledgeDocumentEntity> findDocumentsForRebuild(Long userId, String collection) {
        if (userId == null) {
            return List.of();
        }
        String normalizedCollection = collection == null || collection.isBlank()
                ? null : collection.trim();
        List<KnowledgeDocumentEntity> rows =
                documentMapper.findActiveForRebuild(userId, normalizedCollection);
        return rows == null ? List.of() : rows;
    }

    // ========== Chunks ==========

    public void insertChunks(List<KnowledgeChunkEntity> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return;
        }
        for (KnowledgeChunkEntity chunk : chunks) {
            chunkMapper.insert(chunk);
        }
    }

    public KnowledgeChunkEntity findChunkById(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        return chunkMapper.selectById(id);
    }

    public List<KnowledgeChunkEntity> findChunksByDocumentId(String documentId) {
        if (documentId == null || documentId.isBlank()) {
            return List.of();
        }
        List<KnowledgeChunkEntity> rows = chunkMapper.findByDocumentId(documentId);
        return rows == null ? List.of() : rows;
    }

    public List<KnowledgeChunkEntity> findChildChunksByDocumentId(String documentId) {
        if (documentId == null || documentId.isBlank()) {
            return List.of();
        }
        List<KnowledgeChunkEntity> rows = chunkMapper.findChildrenByDocumentId(documentId);
        return rows == null ? List.of() : rows;
    }

    public List<KnowledgeChunkEntity> findChunksByIds(Collection<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<KnowledgeChunkEntity> rows = chunkMapper.findByIds(ids);
        return rows == null ? List.of() : rows;
    }

    public List<KnowledgeChunkEntity> findVisibleChunksByIds(Long userId, Collection<String> ids,
                                                             String collection, String documentId) {
        if (userId == null || ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<KnowledgeChunkEntity> rows = chunkMapper.findVisibleByIds(userId, ids, collection, documentId);
        return rows == null ? List.of() : rows;
    }

    public KnowledgeChunkEntity findVisibleChunkById(Long userId, String chunkId) {
        if (userId == null || chunkId == null || chunkId.isBlank()) {
            return null;
        }
        return chunkMapper.findVisibleById(userId, chunkId);
    }

    public int deleteChunksByDocumentId(String documentId) {
        if (documentId == null || documentId.isBlank()) {
            return 0;
        }
        return chunkMapper.deleteByDocumentId(documentId);
    }

    // ========== Sparse recall (MySQL FULLTEXT / LIKE fallback) ==========

    public List<KnowledgeChunkEntity> searchFulltext(Long userId, String query, String collection,
                                                     String documentId, int limit) {
        if (userId == null || query == null || query.isBlank() || limit <= 0) {
            return List.of();
        }
        List<KnowledgeChunkEntity> rows = chunkMapper.searchFulltext(userId, query, collection, documentId, limit);
        return rows == null ? List.of() : rows;
    }

    public List<KnowledgeChunkEntity> searchByLike(Long userId, List<String> keywords, String collection,
                                                   String documentId, int limit) {
        if (userId == null || keywords == null || keywords.isEmpty() || limit <= 0) {
            return List.of();
        }
        List<KnowledgeChunkEntity> rows = chunkMapper.searchByLike(userId, keywords, collection, documentId, limit);
        return rows == null ? List.of() : rows;
    }
}
