package uct8086.ai.core.conversation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.core.conversation.understanding.ConversationStateMerger;
import uct8086.ai.core.conversation.understanding.ConversationUnderstandingService;
import uct8086.ai.core.conversation.understanding.QueryNormalizer;
import uct8086.ai.core.conversation.understanding.UnderstandRequest;
import uct8086.ai.core.conversation.understanding.UnderstandingResult;
import uct8086.ai.core.session.SessionManager;

import java.time.Instant;
import java.util.List;

/**
 * Adapter between the agent engine and the conversation-understanding layer:
 * load previous state + recent history → understand → persist new state →
 * return a backwards-compatible {@link QueryRewriteResult}.
 *
 * <p>Never throws on missing/legacy state, history lookup failure, understanding failure
 * or state persistence failure: failures degrade to PASSTHROUGH (normalized raw query +
 * previous state + subject-enriched retrieval query, never a rule-generated clarification).
 */
@Service
public class QueryRewriteService {

    private static final Logger log = LoggerFactory.getLogger(QueryRewriteService.class);

    private final ConversationStateService conversationStateService;
    private final ConversationUnderstandingService understandingService;
    private final SessionManager sessionManager;

    @Autowired
    public QueryRewriteService(ConversationStateService conversationStateService,
                               ConversationUnderstandingService understandingService,
                               SessionManager sessionManager) {
        this.conversationStateService = conversationStateService;
        this.understandingService = understandingService;
        this.sessionManager = sessionManager;
    }

    /** Convenience constructor without session history lookup (tests/lightweight wiring). */
    public QueryRewriteService(ConversationStateService conversationStateService,
                               ConversationUnderstandingService understandingService) {
        this(conversationStateService, understandingService, null);
    }

    /**
     * Understand {@code rawQuery} against the persisted state of the session and persist
     * the resulting state. Recent history is loaded before the current user turn is
     * persisted (the engine calls this before {@code addMessage} for the current message),
     * so the history passed to the understander excludes the current turn.
     */
    public QueryRewriteResult rewriteAndPersist(Long userId, String sessionId, String rawQuery) {
        ConversationState previous = ConversationState.empty();
        try {
            ConversationState loaded = conversationStateService.getState(userId, sessionId);
            if (loaded != null) {
                previous = loaded;
            }
        } catch (Exception e) {
            log.warn("[QUERY-REWRITE] failed to load state for user {} session {}: {}",
                    userId, sessionId, e.getMessage());
        }

        List<AgentMessage> recentHistory = loadRecentHistory(userId, sessionId);
        UnderstandingResult understanding = null;
        try {
            understanding = understandingService.understand(
                    new UnderstandRequest(userId, sessionId, rawQuery, previous, recentHistory));
        } catch (Exception e) {
            log.warn("[QUERY-REWRITE] understanding failed, degrading to passthrough: {}", e.toString());
        }
        if (understanding == null) {
            understanding = fallback(rawQuery, previous, recentHistory);
        }

        try {
            conversationStateService.saveState(userId, sessionId, understanding.state());
        } catch (Exception e) {
            log.warn("[QUERY-REWRITE] failed to persist state for user {} session {}: {}",
                    userId, sessionId, e.getMessage());
        }

        QueryRewriteResult result = QueryRewriteResult.from(understanding);
        ConversationState state = understanding.state();
        String pendingQuestion = state != null && state.pendingClarify() != null
                ? state.pendingClarify().question() : null;
        log.info("[QUERY-REWRITE] session={} source={} model={} confidence={} degraded={} errorReason={} "
                        + "raw='{}' resolved='{}' retrievalQuery='{}' pendingClarify={} history={}",
                sessionId, understanding.source(), understanding.model(), understanding.confidence(),
                understanding.degraded(), understanding.errorReason(), rawQuery,
                result.resolvedQuery(), result.retrievalQuery(), pendingQuestion, recentHistory.size());
        return result;
    }

    private UnderstandingResult fallback(String rawQuery, ConversationState previous,
                                         List<AgentMessage> recentHistory) {
        String normalized = QueryNormalizer.normalize(rawQuery);
        ConversationState state = ConversationStateMerger.passthrough(previous, Instant.now());
        String retrieval = ConversationUnderstandingService.buildRetrievalQuery(
                normalized, state, true, recentHistory);
        return new UnderstandingResult(
                normalized,
                retrieval,
                state,
                false,
                UnderstandingResult.Source.PASSTHROUGH,
                0.0,
                true,
                "error",
                0L,
                java.util.Map.of());
    }

    /**
     * Load the messages persisted before the current turn. History is optional for
     * understanding, so any lookup failure degrades to an empty list instead of failing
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
