package uct8086.ai.core.conversation;

import uct8086.ai.common.model.ConversationState;

/**
 * Result of rewriting one raw user query against the previous conversation state.
 *
 * @param resolvedQuery query to pass downstream (RAG / model / tools)
 * @param state         merged state to persist for the next turn
 * @param rewritten     whether the resolved query differs from the raw query
 */
public record QueryRewriteResult(String resolvedQuery, ConversationState state, boolean rewritten) {

    public boolean needsClarification() {
        return state != null && state.pendingClarify() != null;
    }
}
