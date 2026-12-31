package uct8086.ai.rag.knowledge;

import java.util.Collection;
import java.util.List;

/**
 * Extension hook invoked when knowledge documents are updated, reindexed or deleted.
 * Phase B wires the LLM Wiki stale-marking implementation here; phase A ships with no
 * implementations (Spring injects an empty list).
 */
@FunctionalInterface
public interface KnowledgeStaleHook {

    /**
     * Mark derived wiki pages referencing the affected documents/chunks as stale.
     *
     * @return ids of wiki pages transitioned to {@code stale} (may be empty)
     */
    List<String> markStaleByDocumentIds(Collection<String> documentIds);
}
