package uct8086.ai.core.conversation;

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
 * Rule coverage for the step 1-2 query rewriter: explicit slots/intents, ellipsis
 * follow-ups, subject-less follow-ups, pronouns, topic switching, and ambiguity.
 */
class RuleBasedRewriterTest {

    private final RuleBasedRewriter rewriter = new RuleBasedRewriter();

    @Test
    void threeTurnAcceptanceFlow() {
        // Turn 1: "公司年假有几天？"
        QueryRewriteResult r1 = rewriter.rewrite("公司年假有几天？", ConversationState.empty());
        assertThat(r1.resolvedQuery()).isEqualTo("公司年假有几天？");
        assertThat(r1.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_QUERY_LEAVE_DAYS);
        assertThat(r1.state().topic()).isEqualTo(RuleBasedRewriter.TOPIC_LEAVE);
        assertThat(r1.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("annual");
        assertThat(r1.state().slot(RuleBasedRewriter.SLOT_LEAVE_TYPE).source())
                .isEqualTo(RuleBasedRewriter.SOURCE_USER);
        assertThat(r1.state().schemaVersion()).isEqualTo(ConversationState.CURRENT_SCHEMA_VERSION);
        assertThat(r1.state().updatedAt()).isNotNull();
        assertThat(r1.needsClarification()).isFalse();

        // Turn 2: "病假呢？"
        QueryRewriteResult r2 = rewriter.rewrite("病假呢？", r1.state());
        assertThat(r2.resolvedQuery()).isEqualTo("公司病假有几天？");
        assertThat(r2.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_QUERY_LEAVE_DAYS);
        assertThat(r2.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("sick");
        assertThat(r2.state().slot(RuleBasedRewriter.SLOT_LEAVE_TYPE).source())
                .isEqualTo(RuleBasedRewriter.SOURCE_USER);
        assertThat(r2.rewritten()).isTrue();

        // Turn 3: "怎么申请？"
        QueryRewriteResult r3 = rewriter.rewrite("怎么申请？", r2.state());
        assertThat(r3.resolvedQuery()).isEqualTo("病假怎么申请？");
        assertThat(r3.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_APPLY_FLOW);
        assertThat(r3.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("sick");
        assertThat(r3.state().slot(RuleBasedRewriter.SLOT_LEAVE_TYPE).source())
                .isEqualTo(RuleBasedRewriter.SOURCE_INHERITED);
        assertThat(r3.state().topic()).isEqualTo(RuleBasedRewriter.TOPIC_LEAVE);
        assertThat(r3.state().pendingClarify()).isNull();
    }

    @Test
    void explicitApplyFlowAndLeaveTypeOnFirstTurn() {
        QueryRewriteResult result = rewriter.rewrite("婚假怎么申请？", ConversationState.empty());
        assertThat(result.resolvedQuery()).isEqualTo("婚假怎么申请？");
        assertThat(result.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_APPLY_FLOW);
        assertThat(result.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("marriage");
        assertThat(result.state().slot(RuleBasedRewriter.SLOT_LEAVE_TYPE).source())
                .isEqualTo(RuleBasedRewriter.SOURCE_USER);
        assertThat(result.state().pendingClarify()).isNull();
    }

    @Test
    void longestLeaveLabelWins() {
        QueryRewriteResult result = rewriter.rewrite("陪产假有几天？", ConversationState.empty());
        assertThat(result.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("paternity");
        assertThat(result.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_QUERY_LEAVE_DAYS);
    }

    @Test
    void topicSwitchPushesOldTopicAndDoesNotMisInherit() {
        QueryRewriteResult r1 = rewriter.rewrite("公司年假有几天？", ConversationState.empty());

        // Explicit new topic "报销": old topic leave is pushed, leave_type is cleared.
        QueryRewriteResult r2 = rewriter.rewrite("报销怎么申请？", r1.state());
        assertThat(r2.resolvedQuery()).isEqualTo("报销怎么申请？");
        assertThat(r2.state().topic()).isEqualTo("reimbursement");
        assertThat(r2.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_APPLY_FLOW);
        assertThat(r2.state().topicStack()).containsExactly(RuleBasedRewriter.TOPIC_LEAVE);
        assertThat(r2.state().slot(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isNull();

        // Subject-less follow-up after the switch inherits the new topic, not 病假.
        QueryRewriteResult r3 = rewriter.rewrite("怎么申请？", r2.state());
        assertThat(r3.resolvedQuery()).isEqualTo("报销怎么申请？");
        assertThat(r3.state().slot(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isNull();
        assertThat(r3.state().topic()).isEqualTo("reimbursement");

        // Another switch "工资怎么算？": pushes reimbursement, keeps stack order, no intent inherit.
        QueryRewriteResult r4 = rewriter.rewrite("工资怎么算？", r3.state());
        assertThat(r4.resolvedQuery()).isEqualTo("工资怎么算？");
        assertThat(r4.state().topic()).isEqualTo("salary");
        assertThat(r4.state().intent()).isNull();
        assertThat(r4.state().topicStack()).containsExactly(RuleBasedRewriter.TOPIC_LEAVE, "reimbursement");
        assertThat(r4.state().slot(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isNull();
    }

    @Test
    void noContextDoesNotInheritAndUsesRawQuery() {
        QueryRewriteResult r1 = rewriter.rewrite("怎么申请？", ConversationState.empty());
        assertThat(r1.resolvedQuery()).isEqualTo("怎么申请？");
        assertThat(r1.rewritten()).isFalse();
        assertThat(r1.needsClarification()).isTrue();
        assertThat(r1.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_APPLY_FLOW);
        assertThat(r1.state().slot(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isNull();
        assertThat(r1.state().topic()).isNull();
        assertThat(r1.state().pendingClarify().reason()).isEqualTo("missing_context");

        // Answering the clarification with a leave type completes the remembered intent.
        QueryRewriteResult r2 = rewriter.rewrite("年假", r1.state());
        assertThat(r2.resolvedQuery()).isEqualTo("年假怎么申请？");
        assertThat(r2.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("annual");
        assertThat(r2.state().pendingClarify()).isNull();
    }

    @Test
    void unrelatedFirstTurnStaysStandalone() {
        QueryRewriteResult r1 = rewriter.rewrite("今天天气怎么样？", ConversationState.empty());
        assertThat(r1.resolvedQuery()).isEqualTo("今天天气怎么样？");
        assertThat(r1.state().topic()).isNull();
        assertThat(r1.state().intent()).isNull();
        assertThat(r1.state().slots()).isEmpty();
        assertThat(r1.state().pendingClarify()).isNull();
    }

    @Test
    void pronounResolvesToNearestLeaveType() {
        QueryRewriteResult r1 = rewriter.rewrite("公司年假有几天？", ConversationState.empty());
        QueryRewriteResult r2 = rewriter.rewrite("病假呢？", r1.state());

        QueryRewriteResult pronounApply = rewriter.rewrite("它怎么申请？", r2.state());
        assertThat(pronounApply.resolvedQuery()).isEqualTo("病假怎么申请？");
        assertThat(pronounApply.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_APPLY_FLOW);
        assertThat(pronounApply.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("sick");
        assertThat(pronounApply.state().slot(RuleBasedRewriter.SLOT_LEAVE_TYPE).source())
                .isEqualTo(RuleBasedRewriter.SOURCE_INHERITED);
        assertThat(pronounApply.state().pendingClarify()).isNull();

        QueryRewriteResult pronounEllipsis = rewriter.rewrite("这个呢？", r2.state());
        assertThat(pronounEllipsis.resolvedQuery()).isEqualTo("公司病假有几天？");
        assertThat(pronounEllipsis.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_QUERY_LEAVE_DAYS);
        assertThat(pronounEllipsis.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("sick");

        QueryRewriteResult pronounQuery = rewriter.rewrite("那个有几天？", r2.state());
        assertThat(pronounQuery.resolvedQuery()).isEqualTo("公司病假有几天？");
        assertThat(pronounQuery.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("sick");
    }

    @Test
    void pronounResolvesToCurrentTopicWhenNoLeaveType() {
        QueryRewriteResult r1 = rewriter.rewrite("报销怎么申请？", ConversationState.empty());
        QueryRewriteResult r2 = rewriter.rewrite("那个怎么申请？", r1.state());
        assertThat(r2.resolvedQuery()).isEqualTo("报销怎么申请？");
        assertThat(r2.state().topic()).isEqualTo("reimbursement");

        // Pronoun without any context is ambiguous.
        QueryRewriteResult noContext = rewriter.rewrite("它怎么申请？", ConversationState.empty());
        assertThat(noContext.resolvedQuery()).isEqualTo("它怎么申请？");
        assertThat(noContext.needsClarification()).isTrue();
        assertThat(noContext.state().pendingClarify().reason()).isEqualTo("missing_context");
    }

    @Test
    void ambiguousEllipsisAsksForClarification() {
        // "病假呢？" with no current intent: slot is known but the question is not.
        QueryRewriteResult r1 = rewriter.rewrite("病假呢？", ConversationState.empty());
        assertThat(r1.resolvedQuery()).isEqualTo("病假呢？");
        assertThat(r1.rewritten()).isFalse();
        assertThat(r1.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("sick");
        assertThat(r1.state().intent()).isNull();
        assertThat(r1.state().pendingClarify()).isNotNull();
        assertThat(r1.state().pendingClarify().reason()).isEqualTo("missing_intent");

        // Unknown "X呢" cannot be resolved.
        QueryRewriteResult r2 = rewriter.rewrite("那个呢？", ConversationState.empty());
        assertThat(r2.resolvedQuery()).isEqualTo("那个呢？");
        assertThat(r2.needsClarification()).isTrue();
        assertThat(r2.state().pendingClarify().reason()).isEqualTo("unresolved_reference");
    }

    @Test
    void questionEndingWithNeButContainingIntentIsNotEllipsis() {
        QueryRewriteResult result = rewriter.rewrite("公司年假有几天呢？", ConversationState.empty());
        assertThat(result.resolvedQuery()).isEqualTo("公司年假有几天呢？");
        assertThat(result.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_QUERY_LEAVE_DAYS);
        assertThat(result.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("annual");
        assertThat(result.state().pendingClarify()).isNull();
    }

    @Test
    void shortBareEntityFollowUpInheritsIntent() {
        QueryRewriteResult r1 = rewriter.rewrite("公司年假有几天？", ConversationState.empty());
        QueryRewriteResult r2 = rewriter.rewrite("那病假", r1.state());
        assertThat(r2.resolvedQuery()).isEqualTo("公司病假有几天？");
        assertThat(r2.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("sick");
        assertThat(r2.state().slot(RuleBasedRewriter.SLOT_LEAVE_TYPE).source())
                .isEqualTo(RuleBasedRewriter.SOURCE_USER);
        assertThat(r2.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_QUERY_LEAVE_DAYS);
    }

    @Test
    void blankQueryIsSafe() {
        QueryRewriteResult result = rewriter.rewrite("   ", ConversationState.empty());
        assertThat(result.resolvedQuery()).isEmpty();
        assertThat(result.state()).isNotNull();
        assertThat(result.needsClarification()).isFalse();
    }

    // ========== pendingClarify carry-over ==========

    private ConversationState stateWithPending(String topic, String intent, Map<String, SlotValue> slots,
                                               String question, String reason) {
        return new ConversationState(
                ConversationState.CURRENT_SCHEMA_VERSION,
                topic,
                intent,
                slots,
                List.of(),
                new PendingClarify(question, reason, Instant.parse("2026-01-02T03:04:05Z")),
                Instant.parse("2026-01-02T03:04:05Z"));
    }

    @Test
    void pendingMissingContextAnsweredWithLeaveEntityResolvesAndClearsPending() {
        QueryRewriteResult r1 = rewriter.rewrite("怎么申请？", ConversationState.empty());
        assertThat(r1.needsClarification()).isTrue();
        assertThat(r1.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_APPLY_FLOW);
        assertThat(r1.state().pendingClarify().reason()).isEqualTo("missing_context");

        QueryRewriteResult r2 = rewriter.rewrite("病假", r1.state());
        assertThat(r2.resolvedQuery()).isEqualTo("病假怎么申请？");
        assertThat(r2.rewritten()).isTrue();
        assertThat(r2.needsClarification()).isFalse();
        assertThat(r2.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_APPLY_FLOW);
        assertThat(r2.state().topic()).isEqualTo(RuleBasedRewriter.TOPIC_LEAVE);
        assertThat(r2.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("sick");
        assertThat(r2.state().pendingClarify()).isNull();
    }

    @Test
    void pendingMissingContextAnsweredWithNonLeaveTopicResolves() {
        QueryRewriteResult r1 = rewriter.rewrite("怎么申请？", ConversationState.empty());

        QueryRewriteResult r2 = rewriter.rewrite("报销", r1.state());
        assertThat(r2.resolvedQuery()).isEqualTo("报销怎么申请？");
        assertThat(r2.rewritten()).isTrue();
        assertThat(r2.state().topic()).isEqualTo("reimbursement");
        assertThat(r2.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_APPLY_FLOW);
        assertThat(r2.needsClarification()).isFalse();
    }

    @Test
    void pendingUnresolvedReferenceAnsweredWithLeaveEntityAsksForIntent() {
        QueryRewriteResult r1 = rewriter.rewrite("那个呢？", ConversationState.empty());
        assertThat(r1.needsClarification()).isTrue();
        assertThat(r1.state().pendingClarify().reason()).isEqualTo("unresolved_reference");

        QueryRewriteResult r2 = rewriter.rewrite("病假", r1.state());
        assertThat(r2.resolvedQuery()).isEqualTo("病假");
        assertThat(r2.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("sick");
        assertThat(r2.state().topic()).isEqualTo(RuleBasedRewriter.TOPIC_LEAVE);
        assertThat(r2.state().intent()).isNull();
        // The entity was resolved, but the aspect is still unknown: update the question.
        assertThat(r2.needsClarification()).isTrue();
        assertThat(r2.state().pendingClarify().reason()).isEqualTo("missing_intent");
        assertThat(r2.state().pendingClarify().question()).contains("病假");
    }

    @Test
    void pendingUnresolvedReferenceWithRememberedIntentResolves() {
        ConversationState state = stateWithPending(
                null, RuleBasedRewriter.INTENT_APPLY_FLOW, Map.of(),
                "请问你指的是哪一项？", "unresolved_reference");

        QueryRewriteResult result = rewriter.rewrite("病假", state);
        assertThat(result.resolvedQuery()).isEqualTo("病假怎么申请？");
        assertThat(result.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("sick");
        assertThat(result.state().pendingClarify()).isNull();
    }

    @Test
    void pendingClarifyConfirmedWithYesResolvesFromState() {
        Map<String, SlotValue> slots = new LinkedHashMap<>();
        slots.put(RuleBasedRewriter.SLOT_LEAVE_TYPE,
                new SlotValue("sick", RuleBasedRewriter.SOURCE_USER));
        ConversationState state = stateWithPending(
                RuleBasedRewriter.TOPIC_LEAVE, RuleBasedRewriter.INTENT_APPLY_FLOW, slots,
                "你是指病假怎么申请吗？", "low_confidence");

        QueryRewriteResult result = rewriter.rewrite("是的", state);
        assertThat(result.resolvedQuery()).isEqualTo("病假怎么申请？");
        assertThat(result.rewritten()).isTrue();
        assertThat(result.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_APPLY_FLOW);
        assertThat(result.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("sick");
        assertThat(result.state().pendingClarify()).isNull();
    }

    @Test
    void pendingClarifyConfirmedWithYesButIncompleteStateKeepsClarify() {
        QueryRewriteResult r1 = rewriter.rewrite("怎么申请？", ConversationState.empty());

        QueryRewriteResult result = rewriter.rewrite("是的", r1.state());
        assertThat(result.resolvedQuery()).isEqualTo("是的");
        assertThat(result.rewritten()).isFalse();
        assertThat(result.needsClarification()).isTrue();
        assertThat(result.state().pendingClarify().reason()).isEqualTo("missing_context");
    }

    @Test
    void pendingClarifyCorrectionReplacesSlotAndResolves() {
        Map<String, SlotValue> slots = new LinkedHashMap<>();
        slots.put(RuleBasedRewriter.SLOT_LEAVE_TYPE,
                new SlotValue("sick", RuleBasedRewriter.SOURCE_USER));
        ConversationState state = stateWithPending(
                RuleBasedRewriter.TOPIC_LEAVE, RuleBasedRewriter.INTENT_APPLY_FLOW, slots,
                "你指的是病假吗？", "low_confidence");

        QueryRewriteResult result = rewriter.rewrite("不是，是年假", state);
        assertThat(result.resolvedQuery()).isEqualTo("年假怎么申请？");
        assertThat(result.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("annual");
        assertThat(result.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_APPLY_FLOW);
        assertThat(result.state().pendingClarify()).isNull();
    }

    @Test
    void pendingMissingContextNegationCorrectionResolves() {
        QueryRewriteResult r1 = rewriter.rewrite("怎么申请？", ConversationState.empty());

        QueryRewriteResult result = rewriter.rewrite("不是，是年假", r1.state());
        assertThat(result.resolvedQuery()).isEqualTo("年假怎么申请？");
        assertThat(result.state().slotValue(RuleBasedRewriter.SLOT_LEAVE_TYPE)).isEqualTo("annual");
        assertThat(result.needsClarification()).isFalse();
    }

    @Test
    void newQuestionClearsStalePendingClarify() {
        QueryRewriteResult r1 = rewriter.rewrite("怎么申请？", ConversationState.empty());
        assertThat(r1.needsClarification()).isTrue();

        // A clearly unrelated standalone question clears the stale clarification.
        QueryRewriteResult weather = rewriter.rewrite("今天天气怎么样？", r1.state());
        assertThat(weather.resolvedQuery()).isEqualTo("今天天气怎么样？");
        assertThat(weather.needsClarification()).isFalse();

        // An explicit new topic + intent likewise clears it and resets the topic state.
        QueryRewriteResult newTopic = rewriter.rewrite("报销怎么申请？", r1.state());
        assertThat(newTopic.resolvedQuery()).isEqualTo("报销怎么申请？");
        assertThat(newTopic.state().topic()).isEqualTo("reimbursement");
        assertThat(newTopic.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_APPLY_FLOW);
        assertThat(newTopic.needsClarification()).isFalse();
    }

    @Test
    void cannotDetermineAnswerKeepsPendingClarify() {
        QueryRewriteResult r1 = rewriter.rewrite("怎么申请？", ConversationState.empty());
        String question = r1.state().pendingClarify().question();

        QueryRewriteResult unsure = rewriter.rewrite("不知道", r1.state());
        assertThat(unsure.resolvedQuery()).isEqualTo("不知道");
        assertThat(unsure.rewritten()).isFalse();
        assertThat(unsure.needsClarification()).isTrue();
        assertThat(unsure.state().pendingClarify().reason()).isEqualTo("missing_context");
        assertThat(unsure.state().pendingClarify().question()).isEqualTo(question);

        QueryRewriteResult arbitrary = rewriter.rewrite("随便", r1.state());
        assertThat(arbitrary.needsClarification()).isTrue();
        assertThat(arbitrary.state().pendingClarify().reason()).isEqualTo("missing_context");
    }
}
