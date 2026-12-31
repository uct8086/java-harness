package uct8086.ai.rag.model;

import java.util.List;

/**
 * Request for compiling/rebuilding an LLM Wiki page.
 *
 * @param wikiId      optional existing wiki id to update (version + 1)
 * @param topic       topic (also used as retrieval query when no explicit sources)
 * @param title       optional desired title hint
 * @param collection  optional collection filter / target collection
 * @param documentIds optional explicit source documents
 * @param chunkIds    optional explicit source chunks
 * @param visibility  optional shared/private (defaults to rag.default-visibility)
 */
public record WikiBuildRequest(
        String wikiId,
        String topic,
        String title,
        String collection,
        List<String> documentIds,
        List<String> chunkIds,
        String visibility) {
}
