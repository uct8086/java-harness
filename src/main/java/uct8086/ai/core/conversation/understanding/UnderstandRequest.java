package uct8086.ai.core.conversation.understanding;

import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.ConversationState;

import java.util.List;

/**
 * Input of one conversation-understanding pass.
 *
 * @param userId        owner of the session (diagnostics only; never trusted as a slot)
 * @param sessionId     current session id (diagnostics only)
 * @param rawQuery      original user input, never overwritten
 * @param previousState persisted conversation state (may be {@code null} or empty)
 * @param recentHistory messages persisted before the current turn (may be empty)
 */
public record UnderstandRequest(
        Long userId,
        String sessionId,
        String rawQuery,
        ConversationState previousState,
        List<AgentMessage> recentHistory
) {
    public UnderstandRequest {
        recentHistory = recentHistory == null ? List.of() : List.copyOf(recentHistory);
    }
}
