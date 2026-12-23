package uct8086.ai.rag;

import java.util.List;

/**
 * Document detail returned by management APIs: document metadata plus its chunks.
 */
public record KnowledgeDocumentDetail(KnowledgeDocumentEntity document, List<KnowledgeChunkEntity> chunks) {

    public KnowledgeDocumentDetail {
        chunks = chunks == null ? List.of() : List.copyOf(chunks);
    }
}
