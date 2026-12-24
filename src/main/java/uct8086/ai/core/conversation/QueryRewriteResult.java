package uct8086.ai.core.conversation;

import uct8086.ai.common.model.ConversationState;
import uct8086.ai.core.conversation.understanding.UnderstandingResult;

/**
 * Result of understanding one raw user query against the previous conversation state.
 *
 * <p>Backwards compatible with the original {@code (resolvedQuery, state, rewritten)}
 * shape; the extra fields expose the retrieval-specific query, understanding source and
 * degradation state for logs / trace / tests.
 *
 * @param resolvedQuery  query used for the answer prompt (never null)
 * @param retrievalQuery query used for memory / RAG retrieval (falls back to resolvedQuery)
 * @param state          merged state to persist for the next turn
 * @param rewritten      whether the query was actually rewritten/completed by the LLM
 * @param source         understanding source ({@code LLM|FAST_STANDALONE|PASSTHROUGH}); may be null
 *                       for legacy/constructed results
 * @param confidence     model confidence, 0.0 when unavailable
 * @param degraded       true when an LLM failure/invalid output/low confidence fell back
 * @param errorReason    short fallback reason, or null
 * @param model          effective understanding model name (diagnostics), or null
 */
public record QueryRewriteResult(
        String resolvedQuery,
        String retrievalQuery,
        ConversationState state,
        boolean rewritten,
        UnderstandingResult.Source source,
        double confidence,
        boolean degraded,
        String errorReason,
        String model
) {

    public QueryRewriteResult {
        resolvedQuery = resolvedQuery == null ? "" : resolvedQuery;
        retrievalQuery = retrievalQuery == null || retrievalQuery.isBlank()
                ? resolvedQuery : retrievalQuery;
    }

    /** Backward-compatible constructor: retrieval falls back to resolvedQuery. */
    public QueryRewriteResult(String resolvedQuery, ConversationState state, boolean rewritten) {
        this(resolvedQuery, resolvedQuery, state, rewritten, null, 0.0, false, null, null);
    }

    /** Adapt a new-layer {@link UnderstandingResult} to the legacy service contract. */
    public static QueryRewriteResult from(UnderstandingResult result) {
        if (result == null) {
            return new QueryRewriteResult("", "", null, false,
                    UnderstandingResult.Source.PASSTHROUGH, 0.0, true, "empty_result", null);
        }
        return new QueryRewriteResult(
                result.resolvedQuery(),
                result.retrievalQuery(),
                result.state(),
                result.rewritten(),
                result.source(),
                result.confidence(),
                result.degraded(),
                result.errorReason(),
                result.model());
    }

    public boolean needsClarification() {
        return state != null && state.pendingClarify() != null;
    }
}
