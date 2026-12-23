package uct8086.ai.core.conversation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.core.session.SessionManager;

import java.util.List;

/**
 * Orchestrates one pre-execution rewrite step: load state + recent history ->
 * rewrite query -> persist merged state.
 */
@Service
public class QueryRewriteService {

    private static final Logger log = LoggerFactory.getLogger(QueryRewriteService.class);

    private final ConversationStateService conversationStateService;
    private final QueryRewriter rewriter;
    private final SessionManager sessionManager;

    @Autowired
    public QueryRewriteService(ConversationStateService conversationStateService,
                               @Qualifier("hybridQueryRewriter") QueryRewriter rewriter,
                               SessionManager sessionManager) {
        this.conversationStateService = conversationStateService;
        this.rewriter = rewriter;
        this.sessionManager = sessionManager;
    }

    /** Backward-compatible constructor without session history lookup. */
    public QueryRewriteService(ConversationStateService conversationStateService, QueryRewriter rewriter) {
        this(conversationStateService, rewriter, null);
    }

    /**
     * Rewrite {@code rawQuery} against the persisted state of the session and
     * persist the resulting state. Never throws on missing/legacy state.
     *
     * <p>Recent history is loaded before the current user turn is persisted (the
     * engine calls this before {@code addMessage} for the current message), so the
     * history passed to the rewriter excludes the current turn.
     */
    public QueryRewriteResult rewriteAndPersist(Long userId, String sessionId, String rawQuery) {
        ConversationState previous = conversationStateService.getState(userId, sessionId);
        List<AgentMessage> recentHistory = loadRecentHistory(userId, sessionId);
        QueryRewriteResult result = rewriter.rewrite(rawQuery, previous, recentHistory);
        conversationStateService.saveState(userId, sessionId, result.state());
        ConversationState state = result.state();
        log.info("[QUERY-REWRITE] session={} raw='{}' resolved='{}' rewritten={} intent={} topic={} leave_type={} pendingClarify={} history={}",
                sessionId, rawQuery, result.resolvedQuery(), result.rewritten(),
                state.intent(), state.topic(), state.slotValue("leave_type"),
                state.pendingClarify() != null ? state.pendingClarify().question() : null,
                recentHistory.size());
        return result;
    }

    /**
     * Load the messages persisted before the current turn. History is optional for
     * rewriting, so any lookup failure degrades to an empty list instead of failing
     * the conversation.
     */
    private List<AgentMessage> loadRecentHistory(Long userId, String sessionId) {
        if (sessionManager == null || userId == null || sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        try {
            List<AgentMessage> messages = sessionManager.getMessages(userId, sessionId);
            return messages == null ? List.of() : messages;
        } catch (Exception e) {
            log.warn("[QUERY-REWRITE] failed to load session history for user {} session {}: {}",
                    userId, sessionId, e.getMessage());
            return List.of();
        }
    }
}
