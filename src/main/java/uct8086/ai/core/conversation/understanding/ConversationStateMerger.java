package uct8086.ai.core.conversation.understanding;

import uct8086.ai.common.model.ConversationState;
import uct8086.ai.common.model.ConversationState.PendingClarify;
import uct8086.ai.common.model.ConversationState.SlotValue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure state-merge rules: previous {@link ConversationState} + validated
 * {@link LlmUnderstanding} patch → new state (schema version 1, stored as {@code state_json}).
 *
 * <ul>
 *   <li><b>topic</b>: non-empty patch topic wins. When it differs from a non-empty previous
 *       topic, the old topic is pushed to {@code topicStack} (deduplicated, capped at
 *       {@value #MAX_TOPIC_STACK}), previous topic-scoped slots are dropped and only the new
 *       patch slots remain — except the previous {@code subject}, which is kept as
 *       {@code inherited} when the patch does not provide one.</li>
 *   <li><b>same topic</b> (or no previous topic): previous slots are inherited with
 *       {@code source=inherited}; patch slots override them with {@code source=user}.</li>
 *   <li><b>intent</b>: non-empty patch wins, otherwise inherited.</li>
 *   <li><b>pendingClarify</b>: set only when the patch supplies one, otherwise {@code null}.</li>
 *   <li><b>PASSTHROUGH</b>: previous topic/intent/slots/topicStack are preserved and any
 *       stale {@code pendingClarify} is cleared (never a rule-generated clarification).</li>
 * </ul>
 */
public final class ConversationStateMerger {

    public static final int MAX_TOPIC_STACK = 10;
    public static final String SOURCE_USER = "user";
    public static final String SOURCE_INHERITED = "inherited";
    public static final String DEFAULT_CLARIFY_REASON = "missing_context";

    private ConversationStateMerger() {
    }

    /**
     * Merge a validated LLM patch into the previous state.
     *
     * @param previous        previous state (may be {@code null})
     * @param patch           validated LLM understanding (may be {@code null} → passthrough)
     * @param normalizedQuery normalized current query (reserved for diagnostics/callers)
     * @param now             timestamp for the new state
     */
    public static ConversationState merge(ConversationState previous,
                                          LlmUnderstanding patch,
                                          String normalizedQuery,
                                          Instant now) {
        Instant timestamp = now != null ? now : Instant.now();
        if (patch == null) {
            return passthrough(previous, timestamp);
        }
        ConversationState prev = previous != null ? previous : ConversationState.empty();

        String prevTopic = blankToNull(prev.topic());
        String patchTopic = blankToNull(patch.topic());
        String newTopic = patchTopic != null ? patchTopic : prevTopic;
        String newIntent = blankToNull(patch.intent()) != null ? patch.intent().trim() : prev.intent();

        boolean topicChanged = patchTopic != null && prevTopic != null && !patchTopic.equals(prevTopic);
        List<String> nextStack = new ArrayList<>(prev.topicStack());
        Map<String, SlotValue> nextSlots = new LinkedHashMap<>();

        if (topicChanged) {
            nextStack.remove(prevTopic);
            nextStack.add(prevTopic);
            while (nextStack.size() > MAX_TOPIC_STACK) {
                nextStack.remove(0);
            }
            // Old topic-scoped slots are cleared; keep only the previous subject as a
            // generic fallback unless the new patch explicitly supplies a subject.
            putPatchSlots(nextSlots, patch.slots());
            String previousSubject = blankToNull(prev.slotValue(ConversationState.SLOT_SUBJECT));
            if (previousSubject != null && !nextSlots.containsKey(ConversationState.SLOT_SUBJECT)) {
                nextSlots.put(ConversationState.SLOT_SUBJECT,
                        new SlotValue(previousSubject, SOURCE_INHERITED));
            }
        } else {
            for (Map.Entry<String, SlotValue> entry : prev.slots().entrySet()) {
                SlotValue slot = entry.getValue();
                String value = slot == null ? null : blankToNull(slot.value());
                if (value != null) {
                    nextSlots.put(entry.getKey(), new SlotValue(value, SOURCE_INHERITED));
                }
            }
            putPatchSlots(nextSlots, patch.slots());
        }

        PendingClarify pending = null;
        if (patch.pendingClarify() != null
                && patch.pendingClarify().question() != null
                && !patch.pendingClarify().question().isBlank()) {
            String question = patch.pendingClarify().question().trim();
            String reason = blankToNull(patch.pendingClarify().reason());
            pending = new PendingClarify(question,
                    reason != null ? reason : DEFAULT_CLARIFY_REASON, timestamp);
        }

        return new ConversationState(
                ConversationState.CURRENT_SCHEMA_VERSION,
                newTopic,
                newIntent,
                nextSlots,
                nextStack,
                pending,
                timestamp);
    }

    /**
     * No patch applied (PASSTHROUGH): preserve previous topic/intent/slots/topicStack,
     * clear any stale {@code pendingClarify}. Returns the same instance when there was
     * nothing to clear.
     */
    public static ConversationState passthrough(ConversationState previous, Instant now) {
        ConversationState prev = previous != null ? previous : ConversationState.empty();
        if (prev.pendingClarify() == null) {
            return prev;
        }
        return new ConversationState(
                prev.schemaVersion() > 0 ? prev.schemaVersion() : ConversationState.CURRENT_SCHEMA_VERSION,
                prev.topic(),
                prev.intent(),
                prev.slots(),
                prev.topicStack(),
                null,
                now != null ? now : Instant.now());
    }

    /** Build a state that carries a single pending clarification (e.g. empty query). */
    public static ConversationState withPendingClarify(ConversationState previous,
                                                       String question,
                                                       String reason,
                                                       Instant now) {
        ConversationState prev = previous != null ? previous : ConversationState.empty();
        Instant timestamp = now != null ? now : Instant.now();
        return new ConversationState(
                prev.schemaVersion() > 0 ? prev.schemaVersion() : ConversationState.CURRENT_SCHEMA_VERSION,
                prev.topic(),
                prev.intent(),
                prev.slots(),
                prev.topicStack(),
                new PendingClarify(question, reason, timestamp),
                timestamp);
    }

    private static void putPatchSlots(Map<String, SlotValue> target, Map<String, String> patchSlots) {
        if (patchSlots == null) {
            return;
        }
        for (Map.Entry<String, String> entry : patchSlots.entrySet()) {
            String value = blankToNull(entry.getValue());
            if (entry.getKey() != null && value != null) {
                target.put(entry.getKey(), new SlotValue(value, SOURCE_USER));
            }
        }
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
