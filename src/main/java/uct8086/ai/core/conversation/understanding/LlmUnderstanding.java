package uct8086.ai.core.conversation.understanding;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Validated structured understanding patch produced by the LLM.
 *
 * @param resolvedQuery   standalone question (non-empty, bounded)
 * @param topic           optional free-form topic label (inherits previous when null)
 * @param intent          optional free-form intent label (inherits previous when null)
 * @param slots           arbitrary validated key/value slots (already stripped of reserved keys)
 * @param pendingClarify  optional clarification request, only when genuinely ambiguous
 * @param confidence      model confidence in {@code [0, 1]}
 */
public record LlmUnderstanding(
        String resolvedQuery,
        String topic,
        String intent,
        Map<String, String> slots,
        PendingClarifyPatch pendingClarify,
        double confidence
) {

    public LlmUnderstanding {
        slots = slots == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(slots));
    }

    /** Whitelisted, validated clarification request (question and short reason). */
    public record PendingClarifyPatch(String question, String reason) {
    }

    public LlmUnderstanding withPendingClarify(PendingClarifyPatch pending) {
        return new LlmUnderstanding(resolvedQuery, topic, intent, slots, pending, confidence);
    }
}
