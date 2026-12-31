package uct8086.ai.rag.model;

import java.util.List;

/**
 * Result of a knowledge search.
 *
 * @param hits            ranked hits after filtering and topK truncation
 * @param strategy        {@code hybrid}, {@code vector}, {@code keyword} or {@code none}
 * @param totalCandidates distinct candidates before topK truncation
 * @param vectorHits      number of vector candidates that survived hydration
 * @param sparseHits      number of sparse (FULLTEXT/LIKE) candidates
 * @param reranked        whether LLM rerank reordered the result
 * @param rerankSelected  chunk ids selected/prioritized by LLM rerank (empty when not reranked)
 */
public record KnowledgeSearchResult(
        List<KnowledgeHit> hits,
        String strategy,
        int totalCandidates,
        int vectorHits,
        int sparseHits,
        boolean reranked,
        List<String> rerankSelected) {

    public KnowledgeSearchResult {
        hits = hits == null ? List.of() : List.copyOf(hits);
        strategy = strategy == null ? "none" : strategy;
        rerankSelected = rerankSelected == null ? List.of() : List.copyOf(rerankSelected);
    }

    /** Convenience constructor for callers/tests that do not record rerank-selected ids. */
    public KnowledgeSearchResult(List<KnowledgeHit> hits, String strategy, int totalCandidates,
                                 int vectorHits, int sparseHits, boolean reranked) {
        this(hits, strategy, totalCandidates, vectorHits, sparseHits, reranked,
                reranked
                        ? (hits == null ? List.of() : hits.stream()
                                .map(KnowledgeHit::chunkId)
                                .filter(id -> id != null && !id.isBlank())
                                .toList())
                        : List.of());
    }

    public static KnowledgeSearchResult empty() {
        return new KnowledgeSearchResult(List.of(), "none", 0, 0, 0, false, List.of());
    }

    public boolean isEmpty() {
        return hits.isEmpty();
    }
}
