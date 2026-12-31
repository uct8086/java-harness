package uct8086.ai.rag.model;

import java.util.List;
import uct8086.ai.rag.persistence.KnowledgeChunkEntity;
import uct8086.ai.rag.persistence.KnowledgeDocumentEntity;

/**
 * Document detail returned by management APIs: document metadata plus its chunks.
 */
public record KnowledgeDocumentDetail(KnowledgeDocumentEntity document, List<KnowledgeChunkEntity> chunks) {

    public KnowledgeDocumentDetail {
        chunks = chunks == null ? List.of() : List.copyOf(chunks);
    }
}
