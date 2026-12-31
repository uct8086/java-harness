package uct8086.ai.rag.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Citation/source reference persisted in {@code harness_knowledge_wiki.source_refs_json}
 * and returned with wiki details. {@code citationIndex} is 1-based and matches the
 * {@code [1][2]} markers in the wiki Markdown content.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record WikiSourceRef(
        int citationIndex,
        String chunkId,
        String documentId,
        String contentHash,
        String title,
        String sectionPath,
        String collection) {

    public static WikiSourceRef of(int citationIndex, KnowledgeHit hit) {
        return new WikiSourceRef(citationIndex, hit.chunkId(), hit.documentId(), hit.contentHash(),
                hit.title(), hit.sectionPath(), hit.collection());
    }

    public static WikiSourceRef of(int citationIndex, WikiBuildCandidate candidate) {
        return new WikiSourceRef(citationIndex, candidate.chunkId(), candidate.documentId(),
                candidate.contentHash(), candidate.title(), candidate.sectionPath(), candidate.collection());
    }
}
