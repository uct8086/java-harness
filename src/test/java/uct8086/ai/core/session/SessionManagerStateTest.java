package uct8086.ai.core.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.common.model.ConversationState.SlotValue;
import uct8086.ai.persistence.MessageMapper;
import uct8086.ai.persistence.SessionEntity;
import uct8086.ai.persistence.SessionMapper;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies the MySQL + Redis cache pattern for {@code harness_session.state_json}
 * in {@link SessionManager}, including legacy NULL state handling and cache invalidation.
 */
class SessionManagerStateTest {

    private static final String STATE_KEY = "harness:session:state:7:s1";
    private static final String MESSAGES_KEY = "harness:session:messages:7:s1";

    private SessionMapper sessionMapper;
    private MessageMapper messageMapper;
    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOps;
    private ObjectMapper objectMapper;
    private SessionManager sessionManager;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        sessionMapper = mock(SessionMapper.class);
        messageMapper = mock(MessageMapper.class);
        redisTemplate = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        objectMapper = JsonMapper.builder().findAndAddModules().build();
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(redisTemplate.opsForZSet()).thenReturn(mock(ZSetOperations.class));
        sessionManager = new SessionManager(sessionMapper, messageMapper, redisTemplate, objectMapper);
    }

    private SessionEntity entity(String id, Long userId, String stateJson) {
        SessionEntity e = new SessionEntity();
        e.setId(id);
        e.setUserId(userId);
        e.setName("session");
        e.setCreatedAt(LocalDateTime.now());
        e.setUpdatedAt(LocalDateTime.now());
        e.setMessageCount(0);
        e.setInternal(false);
        e.setStateJson(stateJson);
        return e;
    }

    private ConversationState sampleState() {
        return new ConversationState(
                ConversationState.CURRENT_SCHEMA_VERSION,
                "leave",
                "query_leave_days",
                Map.of("leave_type", new SlotValue("sick", "user")),
                List.of(),
                null,
                java.time.Instant.parse("2026-01-02T03:04:05Z"));
    }

    @Test
    void legacyNullStateReturnsEmptyWithoutError() {
        when(sessionMapper.selectById("s1")).thenReturn(entity("s1", 7L, null));

        Optional<ConversationState> state = sessionManager.getState(7L, "s1");

        assertThat(state).isEmpty();
        verify(valueOps, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void legacyBlankStateReturnsEmptyWithoutError() {
        when(sessionMapper.selectById("s1")).thenReturn(entity("s1", 7L, "   "));
        assertThat(sessionManager.getState(7L, "s1")).isEmpty();
    }

    @Test
    void invalidStateJsonReturnsEmptyWithoutError() {
        when(sessionMapper.selectById("s1")).thenReturn(entity("s1", 7L, "{not-json"));
        assertThat(sessionManager.getState(7L, "s1")).isEmpty();
    }

    @Test
    void getStateLoadsFromDbAndCaches() throws Exception {
        String json = objectMapper.writeValueAsString(sampleState());
        when(sessionMapper.selectById("s1")).thenReturn(entity("s1", 7L, json));

        Optional<ConversationState> loaded = sessionManager.getState(7L, "s1");

        assertThat(loaded).isPresent();
        assertThat(loaded.get().intent()).isEqualTo("query_leave_days");
        assertThat(loaded.get().slotValue("leave_type")).isEqualTo("sick");
        verify(valueOps).set(eq(STATE_KEY), eq(json), any(Duration.class));
    }

    @Test
    void getStateUsesRedisCacheWhenPresent() throws Exception {
        String json = objectMapper.writeValueAsString(sampleState());
        when(valueOps.get(STATE_KEY)).thenReturn(json);

        Optional<ConversationState> loaded = sessionManager.getState(7L, "s1");

        assertThat(loaded).isPresent();
        assertThat(loaded.get().slotValue("leave_type")).isEqualTo("sick");
        verify(sessionMapper, never()).selectById(anyString());
    }

    @Test
    void updateStateWritesDbAndRefreshesCache() {
        when(sessionMapper.selectById("s1")).thenReturn(entity("s1", 7L, null));
        when(sessionMapper.updateStateJson(eq("s1"), anyString())).thenReturn(1);

        boolean saved = sessionManager.updateState(7L, "s1", sampleState());

        assertThat(saved).isTrue();
        verify(sessionMapper).updateStateJson(eq("s1"), contains("\"leave_type\":{\"value\":\"sick\""));
        verify(valueOps).set(eq(STATE_KEY), contains("\"leave_type\":{\"value\":\"sick\""), any(Duration.class));
    }

    @Test
    void updateStateRejectsSessionOwnedByAnotherUser() {
        when(sessionMapper.selectById("s1")).thenReturn(entity("s1", 8L, null));

        boolean saved = sessionManager.updateState(7L, "s1", sampleState());

        assertThat(saved).isFalse();
        verify(sessionMapper, never()).updateStateJson(anyString(), anyString());
        verify(valueOps, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void deleteSessionInvalidatesStateCache() {
        when(sessionMapper.selectById("s1")).thenReturn(entity("s1", 7L, "{}"));

        boolean deleted = sessionManager.deleteSession(7L, "s1");

        assertThat(deleted).isTrue();
        verify(redisTemplate).delete(STATE_KEY);
        verify(redisTemplate).delete(MESSAGES_KEY);
        verify(sessionMapper).deleteById("s1");
    }
}
