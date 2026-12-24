package uct8086.ai.core.conversation.understanding;

import org.junit.jupiter.api.Test;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.common.model.ConversationState.PendingClarify;
import uct8086.ai.common.model.ConversationState.SlotValue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies pure state merge semantics: same-topic inheritance, topic switch stack +
 * slot clearing, subject retention/override, pendingClarify handling and PASSTHROUGH.
 */
class ConversationStateMergerTest {

    private static final Instant NOW = Instant.parse("2026-01-02T03:04:05Z");
    private static final Instant OLD = Instant.parse("2025-12-31T00:00:00Z");

    private static ConversationState previous(String topic, String intent,
                                              Map<String, SlotValue> slots,
                                              List<String> stack,
                                              PendingClarify pending) {
        return new ConversationState(ConversationState.CURRENT_SCHEMA_VERSION,
                topic, intent, slots, stack, pending, OLD);
    }

    private static LlmUnderstanding patch(String resolvedQuery, String topic, String intent,
                                          Map<String, String> slots,
                                          LlmUnderstanding.PendingClarifyPatch pending) {
        return new LlmUnderstanding(resolvedQuery, topic, intent, slots, pending, 0.9);
    }

    private static Map<String, SlotValue> slots(Object... keyValues) {
        Map<String, SlotValue> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            map.put((String) keyValues[i], new SlotValue((String) keyValues[i + 1], "user"));
        }
        return map;
    }

    @Test
    void sameTopicInheritsPreviousSlotsAndPatchOverridesAsUser() {
        ConversationState prev = previous("leave", "query_days",
                slots("subject", "星巴克", "asked", "年假", "leave_type", "年假"),
                List.of(), null);
        LlmUnderstanding p = patch("星巴克爱心假有几天？", "leave", "query_days",
                Map.of("asked", "爱心假"), null);

        ConversationState merged = ConversationStateMerger.merge(prev, p, "爱心假呢", NOW);

        assertThat(merged.topic()).isEqualTo("leave");
        assertThat(merged.intent()).isEqualTo("query_days");
        assertThat(merged.slotValue("subject")).isEqualTo("星巴克");
        assertThat(merged.slot("subject").source()).isEqualTo("inherited");
        assertThat(merged.slotValue("asked")).isEqualTo("爱心假");
        assertThat(merged.slot("asked").source()).isEqualTo("user");
        assertThat(merged.slotValue("leave_type")).isEqualTo("年假");
        assertThat(merged.slot("leave_type").source()).isEqualTo("inherited");
        assertThat(merged.topicStack()).isEmpty();
        assertThat(merged.pendingClarify()).isNull();
        assertThat(merged.updatedAt()).isEqualTo(NOW);
    }

    @Test
    void topicChangePushesOldTopicClearsOldSlotsAndKeepsPreviousSubjectAsFallback() {
        ConversationState prev = previous("leave", "query_days",
                slots("subject", "星巴克", "asked", "年假", "leave_type", "年假"),
                List.of(), null);
        LlmUnderstanding p = patch("星巴克报销标准是什么？", "reimbursement", "query_standard",
                Map.of("asked", "报销标准"), null);

        ConversationState merged = ConversationStateMerger.merge(prev, p, "报销标准呢", NOW);

        assertThat(merged.topic()).isEqualTo("reimbursement");
        assertThat(merged.intent()).isEqualTo("query_standard");
        assertThat(merged.topicStack()).containsExactly("leave");
        assertThat(merged.slots()).containsOnlyKeys("subject", "asked");
        assertThat(merged.slotValue("subject")).isEqualTo("星巴克");
        assertThat(merged.slot("subject").source()).isEqualTo("inherited");
        assertThat(merged.slotValue("asked")).isEqualTo("报销标准");
        assertThat(merged.slot("asked").source()).isEqualTo("user");
    }

    @Test
    void topicChangeWithExplicitNewSubjectOverridesInheritedSubject() {
        ConversationState prev = previous("leave", "query_days",
                slots("subject", "星巴克", "asked", "年假"), List.of(), null);
        LlmUnderstanding p = patch("美团报销怎么申请？", "reimbursement", "apply_flow",
                Map.of("subject", "美团", "asked", "报销"), null);

        ConversationState merged = ConversationStateMerger.merge(prev, p, "美团报销怎么申请", NOW);

        assertThat(merged.slotValue("subject")).isEqualTo("美团");
        assertThat(merged.slot("subject").source()).isEqualTo("user");
        assertThat(merged.slotValue("asked")).isEqualTo("报销");
        assertThat(merged.topicStack()).containsExactly("leave");
    }

    @Test
    void topicStackDeduplicatesAndCapsAtTenMostRecentTopics() {
        ConversationState dedupePrev = previous("t5", "i",
                Map.of(), List.of("t1", "t2", "t5", "t3"), null);
        ConversationState deduped = ConversationStateMerger.merge(dedupePrev,
                patch("q", "t6", "i", Map.of(), null), "q", NOW);
        assertThat(deduped.topicStack()).containsExactly("t1", "t2", "t3", "t5");

        List<String> stack = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            stack.add("t" + i);
        }
        ConversationState cappedPrev = previous("t11", "i", Map.of(), stack, null);
        ConversationState capped = ConversationStateMerger.merge(cappedPrev,
                patch("q", "t12", "i", Map.of(), null), "q", NOW);
        assertThat(capped.topicStack()).hasSize(ConversationStateMerger.MAX_TOPIC_STACK);
        assertThat(capped.topicStack()).doesNotContain("t1");
        assertThat(capped.topicStack()).containsExactly("t2", "t3", "t4", "t5", "t6",
                "t7", "t8", "t9", "t10", "t11");
    }

    @Test
    void emptyPreviousBuildsNewStateFromPatch() {
        LlmUnderstanding p = patch("星巴克年假有几天？", "leave", "query_days",
                Map.of("subject", "星巴克", "asked", "年假"), null);

        ConversationState merged = ConversationStateMerger.merge(null, p, "星巴克年假有几天", NOW);

        assertThat(merged.topic()).isEqualTo("leave");
        assertThat(merged.intent()).isEqualTo("query_days");
        assertThat(merged.slotValue("subject")).isEqualTo("星巴克");
        assertThat(merged.slot("subject").source()).isEqualTo("user");
        assertThat(merged.slotValue("asked")).isEqualTo("年假");
        assertThat(merged.topicStack()).isEmpty();
        assertThat(merged.pendingClarify()).isNull();
        assertThat(merged.updatedAt()).isEqualTo(NOW);
    }

    @Test
    void pendingClarifyIsAppliedFromPatchAndClearedWhenAbsent() {
        ConversationState prev = previous("leave", "query_days",
                slots("subject", "星巴克"), List.of(),
                new PendingClarify("旧问题", "old_reason", OLD));
        LlmUnderstanding clarifying = patch("它呢？", "leave", "query_days", Map.of(),
                new LlmUnderstanding.PendingClarifyPatch("你指的是什么？", "missing_reference"));

        ConversationState withPending = ConversationStateMerger.merge(prev, clarifying, "它呢", NOW);
        assertThat(withPending.pendingClarify()).isNotNull();
        assertThat(withPending.pendingClarify().question()).isEqualTo("你指的是什么？");
        assertThat(withPending.pendingClarify().reason()).isEqualTo("missing_reference");
        assertThat(withPending.pendingClarify().createdAt()).isEqualTo(NOW);

        ConversationState withoutPending = ConversationStateMerger.merge(prev,
                patch("星巴克年假有几天？", "leave", "query_days", Map.of(), null), "年假", NOW);
        assertThat(withoutPending.pendingClarify()).isNull();
    }

    @Test
    void passthroughPreservesPreviousTopicIntentSlotsAndStackButClearsPendingClarify() {
        ConversationState withPending = previous("leave", "query_days",
                slots("subject", "星巴克", "asked", "年假"), List.of("salary"),
                new PendingClarify("旧问题", "old_reason", OLD));

        ConversationState passthrough = ConversationStateMerger.passthrough(withPending, NOW);

        assertThat(passthrough.topic()).isEqualTo("leave");
        assertThat(passthrough.intent()).isEqualTo("query_days");
        assertThat(passthrough.slots()).isEqualTo(withPending.slots());
        assertThat(passthrough.topicStack()).containsExactly("salary");
        assertThat(passthrough.pendingClarify()).isNull();
        assertThat(passthrough.updatedAt()).isEqualTo(NOW);

        ConversationState noPending = previous("leave", "query_days",
                slots("subject", "星巴克"), List.of(), null);
        assertThat(ConversationStateMerger.passthrough(noPending, NOW)).isSameAs(noPending);
        assertThat(ConversationStateMerger.merge(withPending, null, "q", NOW).pendingClarify())
                .isNull();
    }
}
