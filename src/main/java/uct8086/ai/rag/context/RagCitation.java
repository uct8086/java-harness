package uct8086.ai.rag.context;

import java.util.List;
import uct8086.ai.rag.model.WikiSourceRef;

/**
 * One numbered source citation inside an injected RAG context block. Classic knowledge
 * citations carry chunkId/documentId; wiki-first citations carry {@code wikiId} plus the
 * page's {@code sourceRefs}.
 */
public record RagCitation(
        int citationIndex,
        String chunkId,
        String documentId,
        String title,
        String sectionPath,
        String collection,
        double score,
        String wikiId,
        List<WikiSourceRef> sourceRefs) {

    public RagCitation {
        sourceRefs = sourceRefs == null ? List.of() : List.copyOf(sourceRefs);
    }

    /** Backwards-compatible constructor for classic (chunk) citations. */
    public RagCitation(int citationIndex, String chunkId, String documentId, String title,
                       String sectionPath, String collection, double score) {
        this(citationIndex, chunkId, documentId, title, sectionPath, collection, score, null, List.of());
    }
}
