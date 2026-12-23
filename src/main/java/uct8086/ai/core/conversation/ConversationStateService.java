package uct8086.ai.core.conversation;

import org.springframework.stereotype.Service;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.core.session.SessionManager;

/**
 * Loads and saves structured conversation state for a session, delegating
 * persistence and Redis caching to {@link SessionManager}.
 */
@Service
public class ConversationStateService {

    private final SessionManager sessionManager;

    public ConversationStateService(SessionManager sessionManager) {
        this.sessionManager = sessionManager;
    }

    /** Read the session state; missing/blank/legacy state yields {@link ConversationState#empty()}. */
    public ConversationState getState(Long userId, String sessionId) {
        return sessionManager.getState(userId, sessionId).orElseGet(ConversationState::empty);
    }

    /** Persist the session state (MySQL + Redis cache write-through). */
    public boolean saveState(Long userId, String sessionId, ConversationState state) {
        return sessionManager.updateState(userId, sessionId, state);
    }
}
