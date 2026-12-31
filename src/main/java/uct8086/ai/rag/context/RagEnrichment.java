package uct8086.ai.rag.context;

import java.util.List;

/**
 * Result of enriching a system prompt with RAG context: the (possibly extended)
 * prompt plus the numbered citations produced for this turn, so the agent loop can
 * expose them back to API/SSE clients.
 */
public record RagEnrichment(String prompt, List<RagCitation> citations) {

    public RagEnrichment {
        citations = citations == null ? List.of() : List.copyOf(citations);
    }

    /** No knowledge injected: original prompt with an empty citation list. */
    public static RagEnrichment none(String prompt) {
        return new RagEnrichment(prompt, List.of());
    }
}
