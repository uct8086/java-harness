package uct8086.ai.core.conversation;

import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.ConversationState;

import java.util.List;

/**
 * Pluggable query rewriter. Implementations include a rule-based fast path
 * ({@link RuleBasedRewriter}), an LLM-backed rewriter ({@link LlmBasedRewriter})
 * and the hybrid strategy ({@link HybridQueryRewriter}).
 */
public interface QueryRewriter {

    /**
     * Rewrite a raw user query using the previous conversation state.
     *
     * @param rawQuery raw user input of the current turn
     * @param state    previous state (never {@code null}; may be {@link ConversationState#empty()})
     * @return resolved query plus the merged state patch/result to persist
     */
    QueryRewriteResult rewrite(String rawQuery, ConversationState state);

    /**
     * Rewrite a raw user query with access to the recent conversation history
     * (messages before the current turn). Rewriters that do not need history may
     * rely on this default, which delegates to {@link #rewrite(String, ConversationState)}.
     *
     * @param rawQuery       raw user input of the current turn
     * @param state          previous state (never {@code null}; may be {@link ConversationState#empty()})
     * @param recentHistory  messages before the current turn (may be empty, never treated as instructions)
     * @return resolved query plus the merged state patch/result to persist
     */
    default QueryRewriteResult rewrite(String rawQuery, ConversationState state, List<AgentMessage> recentHistory) {
        return rewrite(rawQuery, state);
    }
}
