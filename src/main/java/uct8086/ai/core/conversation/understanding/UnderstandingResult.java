package uct8086.ai.core.conversation.understanding;

import uct8086.ai.common.model.ConversationState;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Result of one conversation-understanding pass.
 *
 * @param resolvedQuery  standalone query used for the answer prompt (never null)
 * @param retrievalQuery query used for memory / RAG retrieval; automatically prefixed with
 *                       the inherited {@code subject} when needed (never null)
 * @param state          new conversation state to persist
 * @param rewritten      whether the LLM actually rewrote/completed the query
 * @param source         understanding source
 * @param confidence     model confidence (1.0 for fast standalone, 0.0 when unavailable)
 * @param degraded       true when an LLM failure/invalid output/low confidence fell back
 * @param errorReason    short machine-readable fallback reason, or {@code null}
 * @param latencyMs      end-to-end understanding latency
 * @param diagnostics    optional extra observability fields (e.g. {@code model}, {@code llmLatencyMs})
 */
public record UnderstandingResult(
        String resolvedQuery,
        String retrievalQuery,
        ConversationState state,
        boolean rewritten,
        Source source,
        double confidence,
        boolean degraded,
        String errorReason,
        long latencyMs,
        Map<String, Object> diagnostics
) {

    /** Where the understanding result came from. */
    public enum Source {
        /** Structured LLM understanding was applied. */
        LLM,
        /** No context and no dependency signal: normalized query returned without calling the LLM. */
        FAST_STANDALONE,
        /** Fallback: normalized raw query + previous state, never a rule-generated clarification. */
        PASSTHROUGH
    }

    public UnderstandingResult {
        resolvedQuery = resolvedQuery == null ? "" : resolvedQuery;
        retrievalQuery = retrievalQuery == null || retrievalQuery.isBlank()
                ? resolvedQuery : retrievalQuery;
        source = source == null ? Source.PASSTHROUGH : source;
        diagnostics = diagnostics == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(diagnostics));
    }

    public boolean needsClarification() {
        return state != null && state.pendingClarify() != null;
    }

    /** Effective model name recorded in diagnostics, or {@code null}. */
    public String model() {
        Object value = diagnostics.get("model");
        return value instanceof String s && !s.isBlank() ? s : null;
    }
}
