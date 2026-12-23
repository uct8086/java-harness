package uct8086.ai.common.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Structured, JSON-serializable conversation state persisted per session
 * ({@code harness_session.state_json}).
 *
 * <p>This is the minimal schema for multi-turn query rewriting (step 1-2).
 * Fields are intentionally small and extensible; unknown JSON properties are
 * ignored on deserialization so older/newer writers stay compatible. A {@code null}
 * or blank {@code state_json} column (legacy data) is treated as no state.
 *
 * @param schemaVersion schema version, currently {@link #CURRENT_SCHEMA_VERSION}
 * @param topic         current domain topic, e.g. {@code leave}, {@code reimbursement}, {@code salary}
 * @param intent        current intent, e.g. {@code query_leave_days}, {@code apply_flow}
 * @param slots         extracted slot values keyed by slot name, e.g. {@code leave_type}
 * @param topicStack    previous topics pushed when the user switches topic (oldest first)
 * @param pendingClarify pending clarification question when the rule cannot resolve a reference
 * @param updatedAt     last state update time
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ConversationState(
        int schemaVersion,
        String topic,
        String intent,
        Map<String, SlotValue> slots,
        List<String> topicStack,
        PendingClarify pendingClarify,
        Instant updatedAt
) {

    public static final int CURRENT_SCHEMA_VERSION = 1;

    public ConversationState {
        slots = slots == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(slots));
        topicStack = topicStack == null ? List.of() : List.copyOf(topicStack);
    }

    /** A state with no conversation context yet. */
    public static ConversationState empty() {
        return new ConversationState(CURRENT_SCHEMA_VERSION, null, null, Map.of(), List.of(), null, null);
    }

    /** Convenience accessor for a single slot. */
    public SlotValue slot(String name) {
        return slots.get(name);
    }

    /** Convenience accessor for a slot value, or {@code null} when absent. */
    public String slotValue(String name) {
        SlotValue slot = slots.get(name);
        return slot != null ? slot.value() : null;
    }

    /**
     * A slot value with provenance.
     *
     * @param value  canonical slot value, e.g. {@code annual}/{@code sick}
     * @param source where the value came from in the current turn: {@code user} or {@code inherited}
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SlotValue(String value, String source) {
    }

    /**
     * A pending clarification question when rewriting is ambiguous.
     *
     * @param question  the clarification question to surface
     * @param reason    short machine-readable reason, e.g. {@code missing_context}
     * @param createdAt when the clarification was raised
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PendingClarify(String question, String reason, Instant createdAt) {
    }
}
