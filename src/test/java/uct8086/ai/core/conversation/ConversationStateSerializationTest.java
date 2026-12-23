package uct8086.ai.core.conversation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.common.model.ConversationState.PendingClarify;
import uct8086.ai.common.model.ConversationState.SlotValue;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * JSON contract of {@link ConversationState}: round-trip, null/legacy tolerance and
 * forward compatibility (unknown fields ignored).
 */
class ConversationStateSerializationTest {

    private final ObjectMapper mapper = JsonMapper.builder().findAndAddModules().build();

    @Test
    void roundTripPreservesAllFields() throws Exception {
        Map<String, SlotValue> slots = new LinkedHashMap<>();
        slots.put("leave_type", new SlotValue("sick", "user"));
        slots.put("days", new SlotValue("3", "inherited"));
        ConversationState original = new ConversationState(
                1,
                "leave",
                "query_leave_days",
                slots,
                List.of("reimbursement", "salary"),
                new PendingClarify("请问你指的是哪一项？", "unresolved_reference",
                        Instant.parse("2026-01-02T03:04:05Z")),
                Instant.parse("2026-01-02T03:04:06Z"));

        String json = mapper.writeValueAsString(original);
        ConversationState restored = mapper.readValue(json, ConversationState.class);

        assertThat(restored).isEqualTo(original);
        assertThat(restored.slotValue("leave_type")).isEqualTo("sick");
        assertThat(restored.slot("leave_type").source()).isEqualTo("user");
        assertThat(restored.topicStack()).containsExactly("reimbursement", "salary");
        assertThat(restored.pendingClarify().reason()).isEqualTo("unresolved_reference");
        assertThat(json).contains("\"schemaVersion\":1");
    }

    @Test
    void ignoresUnknownFieldsAndNormalizesMissingCollections() throws Exception {
        String legacyJson = """
                {
                  "schemaVersion": 1,
                  "intent": "query_leave_days",
                  "slots": { "leave_type": { "value": "annual", "source": "user", "extra": 1 } },
                  "someFutureField": "ignored"
                }
                """;
        ConversationState state = mapper.readValue(legacyJson, ConversationState.class);

        assertThat(state.intent()).isEqualTo("query_leave_days");
        assertThat(state.topic()).isNull();
        assertThat(state.slotValue("leave_type")).isEqualTo("annual");
        assertThat(state.topicStack()).isEmpty();
        assertThat(state.pendingClarify()).isNull();
        assertThat(state.updatedAt()).isNull();
    }

    @Test
    void emptyStateIsSafeToSerialize() throws Exception {
        ConversationState empty = ConversationState.empty();
        String json = mapper.writeValueAsString(empty);
        ConversationState restored = mapper.readValue(json, ConversationState.class);

        assertThat(restored.schemaVersion()).isEqualTo(ConversationState.CURRENT_SCHEMA_VERSION);
        assertThat(restored.slots()).isEmpty();
        assertThat(restored.topicStack()).isEmpty();
        assertThat(restored.pendingClarify()).isNull();
        assertThat(restored.intent()).isNull();
        assertThat(restored.topic()).isNull();
    }
}
