package uct8086.ai.rag.model;

import java.util.Map;
import uct8086.ai.rag.knowledge.KnowledgeIngestService;

/**
 * Ingest request payload accepted by {@link KnowledgeIngestService}.
 *
 * @param content    raw document text (required)
 * @param title      optional title (inferred from the first line when omitted)
 * @param collection optional knowledge collection
 * @param visibility optional {@code shared}/{@code private} (default from configuration)
 * @param metadata   optional client metadata, filtered through a whitelist
 * @param sourceType optional source type (default {@code text})
 * @param sourceRef  optional source reference
 * @param mimeType   optional MIME type
 */
public record KnowledgeIngestCommand(
        String content,
        String title,
        String collection,
        String visibility,
        Map<String, Object> metadata,
        String sourceType,
        String sourceRef,
        String mimeType) {

    public static KnowledgeIngestCommand of(String content, Map<String, Object> metadata) {
        return new KnowledgeIngestCommand(content, null, null, null, metadata, null, null, null);
    }
}
