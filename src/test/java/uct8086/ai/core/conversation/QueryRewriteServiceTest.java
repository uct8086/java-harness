package uct8086.ai.core.conversation;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.core.session.SessionManager;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies {@link QueryRewriteService} loads state and pre-turn history from
 * {@link SessionManager}, passes history into the rewriter overload and persists state.
 */
class QueryRewriteServiceTest {

    private ConversationStateService conversationStateService;
    private QueryRewriter rewriter;
    private SessionManager sessionManager;
    private QueryRewriteService service;

    @BeforeEach
    void setUp() {
        conversationStateService = mock(ConversationStateService.class);
        rewriter = mock(QueryRewriter.class);
        sessionManager = mock(SessionManager.class);
        service = new QueryRewriteService(conversationStateService, rewriter, sessionManager);
    }

    @Test
    void passesPreTurnHistoryFromSessionManagerAndPersistsResolvedState() {
        ConversationState previous = ConversationState.empty();
        List<AgentMessage> history = List.of(
                AgentMessage.user("公司年假有几天？"),
                AgentMessage.assistant("公司年假有 10 天。"));
        ConversationState next = new ConversationState(ConversationState.CURRENT_SCHEMA_VERSION,
                "leave", "query_leave_days", java.util.Map.of(), List.of(), null, java.time.Instant.now());
        QueryRewriteResult expected = new QueryRewriteResult("公司病假有几天？", next, true);

        when(conversationStateService.getState(7L, "s1")).thenReturn(previous);
        when(sessionManager.getMessages(7L, "s1")).thenReturn(history);
        when(rewriter.rewrite("病假呢？", previous, history)).thenReturn(expected);

        QueryRewriteResult result = service.rewriteAndPersist(7L, "s1", "病假呢？");

        assertThat(result).isSameAs(expected);
        verify(rewriter).rewrite("病假呢？", previous, history);
        verify(conversationStateService).saveState(7L, "s1", next);
    }

    @Test
    void historyLookupFailureDegradesToEmptyHistory() {
        ConversationState previous = ConversationState.empty();
        QueryRewriteResult expected = new QueryRewriteResult("今天天气怎么样？", previous, false);
        when(conversationStateService.getState(7L, "s1")).thenReturn(previous);
        when(sessionManager.getMessages(7L, "s1")).thenThrow(new RuntimeException("redis down"));
        when(rewriter.rewrite(eq("今天天气怎么样？"), eq(previous), any())).thenReturn(expected);

        QueryRewriteResult result = service.rewriteAndPersist(7L, "s1", "今天天气怎么样？");

        assertThat(result).isSameAs(expected);
        verify(rewriter).rewrite("今天天气怎么样？", previous, List.of());
        verify(conversationStateService).saveState(7L, "s1", previous);
    }
}
