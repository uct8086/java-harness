package uct8086.ai.rag.model;

/**
 * Outcome of an ingest/reindex operation.
 */
public record KnowledgeIngestResult(
        boolean success,
        String documentId,
        int chunks,
        String title,
        boolean deduplicated,
        String status,
        String error,
        String collection,
        String visibility) {

    public static KnowledgeIngestResult failure(String error) {
        return new KnowledgeIngestResult(false, null, 0, null, false, "failed", error, null, null);
    }
}
