package uct8086.ai.rag.model;

import java.util.List;
import uct8086.ai.rag.persistence.KnowledgeWikiEntity;

/**
 * A wiki search hit: raw wiki entity plus parsed source refs and relevance score.
 */
public record WikiSearchHit(KnowledgeWikiEntity wiki, List<WikiSourceRef> sourceRefs, double score) {

    public WikiSearchHit {
        sourceRefs = sourceRefs == null ? List.of() : List.copyOf(sourceRefs);
    }

    public String wikiId() {
        return wiki == null ? null : wiki.getId();
    }
}
