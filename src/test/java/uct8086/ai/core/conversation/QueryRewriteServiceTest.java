package uct8086.ai.core.conversation;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.common.model.ConversationState.SlotValue;
import uct8086.ai.core.conversation.understanding.ConversationUnderstandingService;
import uct8086.ai.core.conversation.understanding.UnderstandRequest;
import uct8086.ai.core.conversation.understanding.UnderstandingResult;
import uct8086.ai.core.session.SessionManager;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies {@link QueryRewriteService} adapts the new understanding layer: loads state
 * and pre-turn history from {@link SessionManager}, calls understanding, persists the
 * resulting state, and never throws on understanding/state failures.
 */
class QueryRewriteServiceTest {

    private ConversationStateService conversationStateService;
    private ConversationUnderstandingService understandingService;
    private SessionManager sessionManager;
    private QueryRewriteService service;

    @BeforeEach
    void setUp() {
        conversationStateService = mock(ConversationStateService.class);
        understandingService = mock(ConversationUnderstandingService.class);
        sessionManager = mock(SessionManager.class);
        service = new QueryRewriteService(conversationStateService, understandingService, sessionManager);
    }

    private static ConversationState state(String topic, String subject) {
        return new ConversationState(
                ConversationState.CURRENT_SCHEMA_VERSION,
                topic,
                "query_days",
                Map.of("subject", new SlotValue(subject, "user")),
                List.of(),
                null,
                Instant.parse("2026-01-02T03:04:05Z"));
    }

    @Test
    void delegatesUnderstandingWithStateAndPreTurnHistoryThenPersistsState() {
        ConversationState previous = state("leave", "星巴克");
        List<AgentMessage> history = List.of(
                AgentMessage.user("星巴克年假有几天？"),
                AgentMessage.assistant("星巴克中国年假是 12.5 天。"));
        ConversationState next = state("leave", "星巴克");
        UnderstandingResult expected = new UnderstandingResult(
                "星巴克爱心假有几天", "星巴克爱心假有几天", next, true,
                UnderstandingResult.Source.LLM, 0.92, false, null, 15L,
                Map.of("model", "deepseek-chat"));

        when(conversationStateService.getState(7L, "s1")).thenReturn(previous);
        when(sessionManager.getMessages(7L, "s1")).thenReturn(history);
        when(understandingService.understand(any(UnderstandRequest.class))).thenReturn(expected);

        QueryRewriteResult result = service.rewriteAndPersist(7L, "s1", "爱心假呢？");

        ArgumentCaptor<UnderstandRequest> captor = ArgumentCaptor.forClass(UnderstandRequest.class);
        verify(understandingService).understand(captor.capture());
        UnderstandRequest request = captor.getValue();
        assertThat(request.userId()).isEqualTo(7L);
        assertThat(request.sessionId()).isEqualTo("s1");
        assertThat(request.rawQuery()).isEqualTo("爱心假呢？");
        assertThat(request.previousState()).isSameAs(previous);
        assertThat(request.recentHistory()).containsExactlyElementsOf(history);

        assertThat(result.resolvedQuery()).isEqualTo("星巴克爱心假有几天");
        assertThat(result.retrievalQuery()).isEqualTo("星巴克爱心假有几天");
        assertThat(result.state()).isSameAs(next);
        assertThat(result.rewritten()).isTrue();
        assertThat(result.source()).isEqualTo(UnderstandingResult.Source.LLM);
        assertThat(result.confidence()).isEqualTo(0.92);
        assertThat(result.degraded()).isFalse();
        assertThat(result.errorReason()).isNull();
        assertThat(result.model()).isEqualTo("deepseek-chat");
        verify(conversationStateService).saveState(7L, "s1", next);
    }

    @Test
    void historyLookupFailureDegradesToEmptyHistoryAndStillPersists() {
        ConversationState previous = state("leave", "星巴克");
        ConversationState next = state("leave", "星巴克");
        UnderstandingResult expected = new UnderstandingResult(
                "爱心假呢", "星巴克 爱心假呢", next, false,
                UnderstandingResult.Source.PASSTHROUGH, 0.0, true, "llm_timeout", 4L, Map.of());

        when(conversationStateService.getState(7L, "s1")).thenReturn(previous);
        when(sessionManager.getMessages(7L, "s1")).thenThrow(new RuntimeException("redis down"));
        when(understandingService.understand(any(UnderstandRequest.class))).thenReturn(expected);

        QueryRewriteResult result = service.rewriteAndPersist(7L, "s1", "爱心假呢？");

        ArgumentCaptor<UnderstandRequest> captor = ArgumentCaptor.forClass(UnderstandRequest.class);
        verify(understandingService).understand(captor.capture());
        assertThat(captor.getValue().recentHistory()).isEmpty();
        assertThat(result.resolvedQuery()).isEqualTo("爱心假呢");
        assertThat(result.retrievalQuery()).isEqualTo("星巴克 爱心假呢");
        assertThat(result.source()).isEqualTo(UnderstandingResult.Source.PASSTHROUGH);
        verify(conversationStateService).saveState(7L, "s1", next);
    }

    @Test
    void understandingExceptionDegradesToPassthroughWithoutThrowing() {
        ConversationState previous = state("leave", "星巴克");
        when(conversationStateService.getState(7L, "s1")).thenReturn(previous);
        when(sessionManager.getMessages(7L, "s1")).thenReturn(List.of());
        when(understandingService.understand(any(UnderstandRequest.class)))
                .thenThrow(new RuntimeException("boom"));

        QueryRewriteResult result = service.rewriteAndPersist(7L, "s1", "爱心假呢？");

        assertThat(result.resolvedQuery()).isEqualTo("爱心假呢");
        assertThat(result.retrievalQuery()).isEqualTo("星巴克 爱心假呢");
        assertThat(result.source()).isEqualTo(UnderstandingResult.Source.PASSTHROUGH);
        assertThat(result.degraded()).isTrue();
        assertThat(result.errorReason()).isEqualTo("error");
        assertThat(result.state().slotValue("subject")).isEqualTo("星巴克");
        assertThat(result.needsClarification()).isFalse();
        verify(conversationStateService).saveState(7L, "s1", result.state());
    }

    @Test
    void statePersistenceFailureDoesNotThrow() {
        ConversationState previous = state("leave", "星巴克");
        ConversationState next = state("leave", "星巴克");
        UnderstandingResult expected = new UnderstandingResult(
                "爱心假呢", "星巴克 爱心假呢", next, false,
                UnderstandingResult.Source.PASSTHROUGH, 0.0, true, "llm_error", 1L, Map.of());
        when(conversationStateService.getState(7L, "s1")).thenReturn(previous);
        when(sessionManager.getMessages(7L, "s1")).thenReturn(List.of());
        when(understandingService.understand(any(UnderstandRequest.class))).thenReturn(expected);
        when(conversationStateService.saveState(7L, "s1", next))
                .thenThrow(new RuntimeException("db down"));

        QueryRewriteResult result = service.rewriteAndPersist(7L, "s1", "爱心假呢？");

        assertThat(result.state()).isSameAs(next);
        assertThat(result.degraded()).isTrue();
    }
}
