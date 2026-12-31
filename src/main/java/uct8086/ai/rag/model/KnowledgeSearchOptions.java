package uct8086.ai.rag.model;

import uct8086.ai.rag.knowledge.KnowledgeService;

/**
 * Options for {@link KnowledgeService#search(Long, String, KnowledgeSearchOptions)}.
 * Null fields fall back to {@code uct8086.ai.rag.*} configuration defaults.
 */
public record KnowledgeSearchOptions(
        Integer topK,
        String collection,
        String documentId,
        Double similarityThreshold,
        Boolean rerankEnabled,
        Boolean parentChunkEnabled) {

    public static KnowledgeSearchOptions defaults() {
        return new KnowledgeSearchOptions(null, null, null, null, null, null);
    }

    public static KnowledgeSearchOptions of(int topK) {
        return new KnowledgeSearchOptions(topK, null, null, null, null, null);
    }

    public KnowledgeSearchOptions withCollection(String collection) {
        return new KnowledgeSearchOptions(topK, collection, documentId, similarityThreshold,
                rerankEnabled, parentChunkEnabled);
    }
}
