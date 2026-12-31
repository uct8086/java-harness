package uct8086.ai.rag.model;

import java.time.LocalDateTime;
import java.util.List;
import uct8086.ai.rag.persistence.KnowledgeWikiEntity;

/**
 * Wiki page detail DTO returned by services/tools/HTTP APIs.
 */
public record KnowledgeWikiDetail(
        String wikiId,
        Long ownerUserId,
        String visibility,
        String collection,
        String title,
        String topic,
        String summary,
        String content,
        List<WikiSourceRef> sourceRefs,
        String status,
        int version,
        LocalDateTime lastBuiltAt,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {

    public KnowledgeWikiDetail {
        sourceRefs = sourceRefs == null ? List.of() : List.copyOf(sourceRefs);
    }

    public static KnowledgeWikiDetail from(KnowledgeWikiEntity entity, List<WikiSourceRef> sourceRefs) {
        if (entity == null) {
            return null;
        }
        return new KnowledgeWikiDetail(
                entity.getId(),
                entity.getOwnerUserId(),
                entity.getVisibility(),
                entity.getCollection(),
                entity.getTitle(),
                entity.getTopic(),
                entity.getSummary(),
                entity.getContent(),
                sourceRefs,
                entity.getStatus(),
                entity.getVersion() == null ? 1 : entity.getVersion(),
                entity.getLastBuiltAt(),
                entity.getCreatedAt(),
                entity.getUpdatedAt());
    }
}
