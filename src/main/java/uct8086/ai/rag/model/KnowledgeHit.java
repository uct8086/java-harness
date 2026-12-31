package uct8086.ai.rag.model;

/**
 * A retrieved knowledge chunk hydrated from the MySQL truth source.
 *
 * @param chunkId       chunk UUID (= pgvector document id)
 * @param documentId    owning document UUID
 * @param title         document/chunk title
 * @param sectionPath   heading path within the document (nullable)
 * @param content       child chunk content
 * @param parentContent Small-to-Big parent context when expanded (nullable)
 * @param score         final ranking score (RRF when fused, otherwise similarity)
 * @param contentHash   SHA-256 of the chunk content
 * @param collection    knowledge collection (nullable)
 * @param chunkIndex    chunk index within the document
 */
public record KnowledgeHit(
        String chunkId,
        String documentId,
        String title,
        String sectionPath,
        String content,
        String parentContent,
        double score,
        String contentHash,
        String collection,
        int chunkIndex) {

    public KnowledgeHit withParentContent(String parent) {
        return new KnowledgeHit(chunkId, documentId, title, sectionPath, content, parent,
                score, contentHash, collection, chunkIndex);
    }

    /** Content used for prompt injection: parent context when available, else child chunk. */
    public String effectiveContent() {
        return parentContent != null && !parentContent.isBlank() ? parentContent : content;
    }
}
