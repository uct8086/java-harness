package uct8086.ai.core.conversation;

import org.springframework.stereotype.Component;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.common.model.ConversationState.PendingClarify;
import uct8086.ai.common.model.ConversationState.SlotValue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Rule-based (no LLM) query rewriter for multi-turn conversations.
 *
 * <p>Covers, in priority order:
 * <ol>
 *   <li>Ellipsis follow-up {@code "X呢？"} without an intent keyword: inherits the current
 *       intent and replaces the referenced entity ({@code 病假呢？} -> {@code 公司病假有几天？}).</li>
 *   <li>Explicit new topic (e.g. {@code 报销/工资}): switches topic, pushes the old topic onto
 *       {@code topicStack}, clears incompatible slots (no mis-inheritance).</li>
 *   <li>Explicit leave-type slot ({@code 年假/病假/事假/婚假/产假/陪产假/丧假}).</li>
 *   <li>Intent-only follow-up without an entity ({@code 怎么申请？}): inherits the current
 *       leave type / topic and completes the query ({@code 病假怎么申请？}).</li>
 *   <li>Pronouns ({@code 它/这个/那个/该}) resolved to the nearest entity/topic.</li>
 *   <li>Low-confidence / ambiguous references set {@code pendingClarify} and keep the raw query.</li>
 * </ol>
 * With no prior context nothing is inherited and the raw query is used as-is.
 */
@Component
public class RuleBasedRewriter implements QueryRewriter {

    public static final String INTENT_QUERY_LEAVE_DAYS = "query_leave_days";
    public static final String INTENT_APPLY_FLOW = "apply_flow";
    public static final String TOPIC_LEAVE = "leave";
    public static final String SLOT_LEAVE_TYPE = "leave_type";
    public static final String SOURCE_USER = "user";
    public static final String SOURCE_INHERITED = "inherited";

    private static final String DEFAULT_LEAVE_DAYS_TEMPLATE_PREFIX = "公司";
    private static final String DEFAULT_APPLY_FLOW_SUFFIX = "怎么申请？";

    /** Leave labels ordered longest-first so {@code 陪产假} wins over {@code 产假}. */
    private static final Map<String, String> LEAVE_TYPE_BY_LABEL = new LinkedHashMap<>();

    static {
        LEAVE_TYPE_BY_LABEL.put("陪产假", "paternity");
        LEAVE_TYPE_BY_LABEL.put("产假", "maternity");
        LEAVE_TYPE_BY_LABEL.put("婚假", "marriage");
        LEAVE_TYPE_BY_LABEL.put("丧假", "bereavement");
        LEAVE_TYPE_BY_LABEL.put("年假", "annual");
        LEAVE_TYPE_BY_LABEL.put("病假", "sick");
        LEAVE_TYPE_BY_LABEL.put("事假", "personal");
    }

    private static final Map<String, String> LEAVE_LABEL_BY_TYPE = LEAVE_TYPE_BY_LABEL.entrySet().stream()
            .collect(Collectors.toMap(Map.Entry::getValue, Map.Entry::getKey, (a, b) -> a));

    /** Non-leave topics ordered by specificity. */
    private static final Map<String, String> TOPIC_BY_LABEL = new LinkedHashMap<>();

    static {
        TOPIC_BY_LABEL.put("报销", "reimbursement");
        TOPIC_BY_LABEL.put("工资", "salary");
        TOPIC_BY_LABEL.put("薪资", "salary");
        TOPIC_BY_LABEL.put("薪水", "salary");
        TOPIC_BY_LABEL.put("考勤", "attendance");
        TOPIC_BY_LABEL.put("社保", "social_insurance");
        TOPIC_BY_LABEL.put("公积金", "housing_fund");
    }

    private static final Map<String, String> TOPIC_LABEL_BY_TYPE = Map.of(
            TOPIC_LEAVE, "请假",
            "reimbursement", "报销",
            "salary", "工资",
            "attendance", "考勤",
            "social_insurance", "社保",
            "housing_fund", "公积金"
    );

    private static final Pattern APPLY_FLOW_PATTERN = Pattern.compile(
            "怎么申请|如何申请|申请流程|怎么请|在哪申请|怎样申请|如何办理|怎么办理");

    private static final Pattern QUERY_DAYS_PATTERN = Pattern.compile(
            "有几天|几天|多少天|天数|多少日");

    /** Pronouns that can refer back to the current leave type / topic. "应该" is excluded. */
    private static final Pattern PRONOUN_PATTERN = Pattern.compile("它|这个|那个|(?<!应)该");

    /** Affirmative/confirmation answers used to resolve a pending clarification. */
    private static final Pattern AFFIRMATIVE_PATTERN = Pattern.compile(
            "^(是|是的|是呀|是啊|对的?|对呀|没错|好|好的|好吧|嗯+|恩+|行|可以|确认|确定|没问题|ok|yes)$",
            Pattern.CASE_INSENSITIVE);

    /** Negative/correction answers ("不是，是年假" / "不对" / "不是"). */
    private static final Pattern NEGATIVE_PATTERN = Pattern.compile(
            "^(不是|不对|不|错了|搞错|否|不行|不要)");

    /** "Cannot decide" answers: keep the pending clarification instead of guessing. */
    private static final Pattern UNCERTAIN_PATTERN = Pattern.compile(
            "不知道|不清楚|不确定|不明白|没明白|没听懂|听不懂|随便|都行|都可以|你看着办|忘记了|忘了");

    /** Signals that the input is clearly a new standalone question rather than an answer. */
    private static final Pattern NEW_QUESTION_PATTERN = Pattern.compile(
            "怎么|如何|什么|为什么|多少|几天|几号|哪|谁|是不是|有没有|能不能|可不可以|怎么样|怎样|吗$|呢$");

    @Override
    public QueryRewriteResult rewrite(String rawQuery, ConversationState state) {
        ConversationState prev = state != null ? state : ConversationState.empty();
        String raw = rawQuery == null ? "" : rawQuery.trim();
        Instant now = Instant.now();

        if (raw.isEmpty()) {
            return new QueryRewriteResult("", build(prev.topic(), prev.intent(), copySlots(prev),
                    copyStack(prev), prev.pendingClarify(), now), false);
        }

        String q = stripTrailingPunctuation(raw);
        String explicitLeave = extractLeaveType(q);
        String explicitTopic = extractTopic(q);
        String queryIntent = detectIntent(q);

        // 0) Carry over a pending clarification. Pure answer signals (confirmation /
        //    cannot-decide / negative without an explicit entity/intent) are handled
        //    here; explicit entities/intents fall through to the handlers below which
        //    are pending-aware; clearly new questions clear the stale clarification.
        if (prev.pendingClarify() != null
                && explicitLeave == null && explicitTopic == null && queryIntent == null) {
            if (AFFIRMATIVE_PATTERN.matcher(q).matches()) {
                return handlePendingConfirmation(raw, prev, now);
            }
            if (isUncertain(q) || NEGATIVE_PATTERN.matcher(q).find()
                    || !isClearlyNewQuestion(raw, q)) {
                return keepPendingClarify(raw, prev, now);
            }
            // Clearly a new question: normal handling below clears the stale pendingClarify.
        }

        // 1) Ellipsis "X呢" (without an intent keyword, otherwise it is a full question).
        if (queryIntent == null && q.endsWith("呢")) {
            return handleEllipsis(raw, q, prev, now);
        }

        // 2) Explicit new topic (non-leave): topic switch, do not inherit old slots.
        if (explicitTopic != null) {
            return handleTopicSwitch(raw, explicitTopic, queryIntent, prev, now);
        }

        // 3) Explicit leave-type slot.
        if (explicitLeave != null) {
            return handleExplicitLeave(raw, explicitLeave, queryIntent, prev, now);
        }

        // 4) Intent-only follow-up without a new entity.
        if (queryIntent != null) {
            return handleIntentFollowUp(raw, queryIntent, prev, now);
        }

        // 5) Pronoun without an explicit entity/intent.
        if (PRONOUN_PATTERN.matcher(q).find()) {
            return handlePronoun(raw, prev, now);
        }

        // 6) No recognized signal: standalone question, keep context, use raw query as-is.
        return standalone(raw, prev, now);
    }

    /**
     * Whether {@code rawQuery} carries an explicit recognized signal (leave-type slot,
     * topic, intent keyword, recognized ellipsis base or pronoun). Used by the hybrid
     * rewriter to keep the rule fast path even when the resulting state is identical to
     * the previous state (e.g. the user repeats an explicit question).
     */
    boolean hasExplicitSignal(String rawQuery) {
        String raw = rawQuery == null ? "" : rawQuery.trim();
        if (raw.isEmpty()) {
            return false;
        }
        String q = stripTrailingPunctuation(raw);
        if (extractLeaveType(q) != null || extractTopic(q) != null || detectIntent(q) != null) {
            return true;
        }
        if (PRONOUN_PATTERN.matcher(q).find()) {
            return true;
        }
        if (q.endsWith("呢")) {
            String base = q.substring(0, q.length() - 1).trim();
            return extractLeaveType(base) != null
                    || extractTopic(base) != null
                    || PRONOUN_PATTERN.matcher(base).find();
        }
        return false;
    }

    // ========== Rule handlers ==========

    private QueryRewriteResult handleEllipsis(String raw, String q, ConversationState prev, Instant now) {
        String base = q.substring(0, q.length() - 1).trim();
        String leaveType = extractLeaveType(base);
        String topic = extractTopic(base);
        boolean pronoun = PRONOUN_PATTERN.matcher(base).find();

        if (leaveType != null) {
            return ellipsisWithLeave(raw, leaveType, prev, now);
        }
        if (topic != null) {
            return ellipsisWithTopic(raw, topic, prev, now);
        }
        if (pronoun) {
            return ellipsisWithPronoun(raw, prev, now);
        }

        // Unrecognized "X呢": cannot tell what X refers to.
        PendingClarify clarify = new PendingClarify(
                "请问你指的是哪一项？例如年假、病假、报销等。", "unresolved_reference", now);
        ConversationState next = build(prev.topic(), prev.intent(), copySlots(prev), copyStack(prev), clarify, now);
        return new QueryRewriteResult(raw, next, false);
    }

    private QueryRewriteResult ellipsisWithLeave(String raw, String leaveType, ConversationState prev, Instant now) {
        List<String> stack = copyStack(prev);
        Map<String, SlotValue> slots = new LinkedHashMap<>();
        boolean sameTopic = prev.topic() == null || TOPIC_LEAVE.equals(prev.topic());
        if (sameTopic) {
            slots.putAll(prev.slots());
        } else {
            stack.add(prev.topic());
        }
        slots.put(SLOT_LEAVE_TYPE, new SlotValue(leaveType, SOURCE_USER));

        String label = leaveLabel(leaveType);
        String intent = prev.intent();
        if (intent == null) {
            PendingClarify clarify = new PendingClarify(
                    "请问你想了解" + label + "的哪方面？例如天数或申请流程。", "missing_intent", now);
            ConversationState next = build(TOPIC_LEAVE, null, slots, stack, clarify, now);
            return new QueryRewriteResult(raw, next, false);
        }
        String resolved = template(intent, label);
        ConversationState next = build(TOPIC_LEAVE, intent, slots, stack, null, now);
        return new QueryRewriteResult(resolved, next, !resolved.equals(raw));
    }

    private QueryRewriteResult ellipsisWithTopic(String raw, String topic, ConversationState prev, Instant now) {
        List<String> stack = copyStack(prev);
        Map<String, SlotValue> slots = new LinkedHashMap<>();
        boolean sameTopic = topic.equals(prev.topic());
        if (prev.topic() != null && !sameTopic) {
            stack.add(prev.topic());
        } else if (sameTopic) {
            slots.putAll(prev.slots());
        }

        String label = topicLabel(topic);
        String intent = prev.intent();
        if (intent == null) {
            PendingClarify clarify = new PendingClarify(
                    "请问你想了解" + label + "的哪方面？例如天数或申请流程。", "missing_intent", now);
            ConversationState next = build(topic, null, slots, stack, clarify, now);
            return new QueryRewriteResult(raw, next, false);
        }
        String resolved = template(intent, label);
        ConversationState next = build(topic, intent, slots, stack, null, now);
        return new QueryRewriteResult(resolved, next, !resolved.equals(raw));
    }

    private QueryRewriteResult ellipsisWithPronoun(String raw, ConversationState prev, Instant now) {
        SlotValue leaveSlot = prev.slots().get(SLOT_LEAVE_TYPE);
        List<String> stack = copyStack(prev);
        Map<String, SlotValue> slots = new LinkedHashMap<>(prev.slots());
        String label;
        String topic;
        if (leaveSlot != null && leaveSlot.value() != null) {
            label = leaveLabel(leaveSlot.value());
            if (prev.topic() != null && !TOPIC_LEAVE.equals(prev.topic())) {
                stack.add(prev.topic());
            }
            topic = TOPIC_LEAVE;
            slots.put(SLOT_LEAVE_TYPE, new SlotValue(leaveSlot.value(), SOURCE_INHERITED));
        } else if (prev.topic() != null) {
            label = topicLabel(prev.topic());
            topic = prev.topic();
        } else {
            PendingClarify clarify = new PendingClarify(
                    "请问你指的是哪一项？例如年假、病假、报销等。", "unresolved_reference", now);
            ConversationState next = build(prev.topic(), prev.intent(), copySlots(prev), copyStack(prev), clarify, now);
            return new QueryRewriteResult(raw, next, false);
        }

        String intent = prev.intent();
        if (intent == null) {
            PendingClarify clarify = new PendingClarify(
                    "请问你想了解" + label + "的哪方面？例如天数或申请流程。", "missing_intent", now);
            ConversationState next = build(topic, null, slots, stack, clarify, now);
            return new QueryRewriteResult(raw, next, false);
        }
        String resolved = template(intent, label);
        ConversationState next = build(topic, intent, slots, stack, null, now);
        return new QueryRewriteResult(resolved, next, !resolved.equals(raw));
    }

    private QueryRewriteResult handleTopicSwitch(String raw, String topic, String queryIntent,
                                                 ConversationState prev, Instant now) {
        List<String> stack = copyStack(prev);
        Map<String, SlotValue> slots = new LinkedHashMap<>();
        boolean sameTopic = topic.equals(prev.topic());
        if (prev.topic() != null && !sameTopic) {
            stack.add(prev.topic());
        }
        if (sameTopic) {
            slots.putAll(prev.slots());
        }

        boolean wasPending = prev.pendingClarify() != null;
        String intent;
        String resolved = raw;
        PendingClarify clarify = null;
        if (queryIntent != null) {
            intent = queryIntent;
        } else if (sameTopic || (wasPending && prev.intent() != null)) {
            intent = prev.intent();
            if (wasPending && intent != null) {
                // Answering the clarification with a topic: complete the remembered intent.
                resolved = template(intent, topicLabel(topic));
            }
        } else {
            // Explicit topic switch with no intent keyword: do not inherit the old intent.
            intent = null;
        }
        if (wasPending && intent == null) {
            // The entity is now known but the aspect/intent is still unclear.
            clarify = new PendingClarify(
                    "请问你想了解" + topicLabel(topic) + "的哪方面？例如天数或申请流程。",
                    "missing_intent", now);
        }
        ConversationState next = build(topic, intent, slots, stack, clarify, now);
        return new QueryRewriteResult(resolved, next, !resolved.equals(raw));
    }

    private QueryRewriteResult handleExplicitLeave(String raw, String leaveType, String queryIntent,
                                                   ConversationState prev, Instant now) {
        List<String> stack = copyStack(prev);
        Map<String, SlotValue> slots = new LinkedHashMap<>();
        boolean sameTopic = prev.topic() == null || TOPIC_LEAVE.equals(prev.topic());
        if (sameTopic) {
            slots.putAll(prev.slots());
        } else {
            stack.add(prev.topic());
        }
        slots.put(SLOT_LEAVE_TYPE, new SlotValue(leaveType, SOURCE_USER));

        boolean wasPending = prev.pendingClarify() != null;
        boolean correction = NEGATIVE_PATTERN.matcher(stripTrailingPunctuation(raw)).find();
        String label = leaveLabel(leaveType);
        String intent;
        String resolved;
        if (queryIntent != null) {
            intent = queryIntent;
            resolved = (wasPending && correction) ? template(intent, label) : raw;
        } else if ((sameTopic || wasPending) && prev.intent() != null) {
            // Short follow-up such as "那病假" without an intent keyword: inherit and complete.
            intent = prev.intent();
            resolved = template(intent, label);
        } else {
            intent = null;
            resolved = raw;
            PendingClarify clarify = new PendingClarify(
                    "请问你想了解" + label + "的哪方面？例如天数或申请流程。", "missing_intent", now);
            ConversationState next = build(TOPIC_LEAVE, null, slots, stack, clarify, now);
            return new QueryRewriteResult(resolved, next, false);
        }
        ConversationState next = build(TOPIC_LEAVE, intent, slots, stack, null, now);
        return new QueryRewriteResult(resolved, next, !resolved.equals(raw));
    }

    private QueryRewriteResult handleIntentFollowUp(String raw, String queryIntent,
                                                    ConversationState prev, Instant now) {
        SlotValue leaveSlot = prev.slots().get(SLOT_LEAVE_TYPE);
        boolean hasLeave = leaveSlot != null && leaveSlot.value() != null;
        boolean hasTopic = prev.topic() != null;

        if (!hasLeave && !hasTopic) {
            // No context to inherit from: ask for clarification and remember the intent.
            String question = INTENT_APPLY_FLOW.equals(queryIntent)
                    ? "请问你想咨询哪一项的申请流程？例如年假、病假等。"
                    : "请问你想查询哪一项的天数？例如年假、病假等。";
            PendingClarify clarify = new PendingClarify(question, "missing_context", now);
            ConversationState next = build(null, queryIntent, copySlots(prev), copyStack(prev), clarify, now);
            return new QueryRewriteResult(raw, next, false);
        }

        Map<String, SlotValue> slots = new LinkedHashMap<>(prev.slots());
        String label;
        String topic;
        if (hasLeave) {
            label = leaveLabel(leaveSlot.value());
            topic = TOPIC_LEAVE;
            slots.put(SLOT_LEAVE_TYPE, new SlotValue(leaveSlot.value(), SOURCE_INHERITED));
        } else {
            label = topicLabel(prev.topic());
            topic = prev.topic();
        }

        String resolved = template(queryIntent, label);
        ConversationState next = build(topic, queryIntent, slots, copyStack(prev), null, now);
        return new QueryRewriteResult(resolved, next, !resolved.equals(raw));
    }

    private QueryRewriteResult handlePronoun(String raw, ConversationState prev, Instant now) {
        SlotValue leaveSlot = prev.slots().get(SLOT_LEAVE_TYPE);
        List<String> stack = copyStack(prev);
        Map<String, SlotValue> slots = new LinkedHashMap<>(prev.slots());
        String label;
        String topic;
        if (leaveSlot != null && leaveSlot.value() != null) {
            label = leaveLabel(leaveSlot.value());
            if (prev.topic() != null && !TOPIC_LEAVE.equals(prev.topic())) {
                stack.add(prev.topic());
            }
            topic = TOPIC_LEAVE;
            slots.put(SLOT_LEAVE_TYPE, new SlotValue(leaveSlot.value(), SOURCE_INHERITED));
        } else if (prev.topic() != null) {
            label = topicLabel(prev.topic());
            topic = prev.topic();
        } else {
            PendingClarify clarify = new PendingClarify(
                    "请问你指的是哪一项？例如年假、病假、报销等。", "unresolved_reference", now);
            ConversationState next = build(prev.topic(), prev.intent(), copySlots(prev), copyStack(prev), clarify, now);
            return new QueryRewriteResult(raw, next, false);
        }

        String resolved = PRONOUN_PATTERN.matcher(raw).replaceAll(Matcher.quoteReplacement(label));
        ConversationState next = build(topic, prev.intent(), slots, stack, null, now);
        return new QueryRewriteResult(resolved, next, !resolved.equals(raw));
    }

    private QueryRewriteResult standalone(String raw, ConversationState prev, Instant now) {
        ConversationState next = build(prev.topic(), prev.intent(), copySlots(prev), copyStack(prev), null, now);
        return new QueryRewriteResult(raw, next, false);
    }

    // ========== Pending clarification carry-over ==========

    private QueryRewriteResult handlePendingConfirmation(String raw, ConversationState prev, Instant now) {
        String intent = prev.intent();
        String label = resolveEntityLabel(prev);
        if (intent == null || label == null) {
            // Not enough state to build a complete query: ask again / keep the question.
            return keepPendingClarify(raw, prev, now);
        }
        Map<String, SlotValue> slots = copySlots(prev);
        String topic = slots.get(SLOT_LEAVE_TYPE) != null && slots.get(SLOT_LEAVE_TYPE).value() != null
                ? TOPIC_LEAVE
                : prev.topic();
        String resolved = template(intent, label);
        ConversationState next = build(topic, intent, slots, copyStack(prev), null, now);
        return new QueryRewriteResult(resolved, next, !resolved.equals(raw));
    }

    private QueryRewriteResult keepPendingClarify(String raw, ConversationState prev, Instant now) {
        ConversationState next = build(prev.topic(), prev.intent(), copySlots(prev),
                copyStack(prev), prev.pendingClarify(), now);
        return new QueryRewriteResult(raw, next, false);
    }

    private static String resolveEntityLabel(ConversationState state) {
        SlotValue leaveSlot = state.slots().get(SLOT_LEAVE_TYPE);
        if (leaveSlot != null && leaveSlot.value() != null) {
            return leaveLabel(leaveSlot.value());
        }
        if (state.topic() != null) {
            return topicLabel(state.topic());
        }
        return null;
    }

    private static boolean isUncertain(String query) {
        return UNCERTAIN_PATTERN.matcher(query).find();
    }

    private static boolean isClearlyNewQuestion(String raw, String q) {
        if (raw == null) {
            return false;
        }
        String trimmed = raw.trim();
        if (trimmed.endsWith("？") || trimmed.endsWith("?")) {
            return true;
        }
        return NEW_QUESTION_PATTERN.matcher(q).find();
    }

    // ========== Extraction helpers ==========

    private static String detectIntent(String query) {
        if (APPLY_FLOW_PATTERN.matcher(query).find()) {
            return INTENT_APPLY_FLOW;
        }
        if (QUERY_DAYS_PATTERN.matcher(query).find()) {
            return INTENT_QUERY_LEAVE_DAYS;
        }
        return null;
    }

    private static String extractLeaveType(String query) {
        for (Map.Entry<String, String> entry : LEAVE_TYPE_BY_LABEL.entrySet()) {
            if (query.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static String extractTopic(String query) {
        for (Map.Entry<String, String> entry : TOPIC_BY_LABEL.entrySet()) {
            if (query.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static String leaveLabel(String leaveType) {
        return LEAVE_LABEL_BY_TYPE.getOrDefault(leaveType, leaveType);
    }

    private static String topicLabel(String topic) {
        return TOPIC_LABEL_BY_TYPE.getOrDefault(topic, topic);
    }

    private static String template(String intent, String entityLabel) {
        if (INTENT_APPLY_FLOW.equals(intent)) {
            return entityLabel + DEFAULT_APPLY_FLOW_SUFFIX;
        }
        if (INTENT_QUERY_LEAVE_DAYS.equals(intent)) {
            return DEFAULT_LEAVE_DAYS_TEMPLATE_PREFIX + entityLabel + "有几天？";
        }
        return entityLabel;
    }

    private static String stripTrailingPunctuation(String input) {
        String s = input == null ? "" : input.trim();
        while (!s.isEmpty()) {
            char c = s.charAt(s.length() - 1);
            if (Character.isWhitespace(c) || "？?。.!！，,；;：:".indexOf(c) >= 0) {
                s = s.substring(0, s.length() - 1);
            } else {
                break;
            }
        }
        return s;
    }

    private static Map<String, SlotValue> copySlots(ConversationState state) {
        return new LinkedHashMap<>(state.slots());
    }

    private static List<String> copyStack(ConversationState state) {
        return new ArrayList<>(state.topicStack());
    }

    private static ConversationState build(String topic, String intent, Map<String, SlotValue> slots,
                                           List<String> topicStack, PendingClarify clarify, Instant now) {
        return new ConversationState(
                ConversationState.CURRENT_SCHEMA_VERSION,
                topic,
                intent,
                slots == null ? Map.of() : slots,
                topicStack == null ? List.of() : topicStack,
                clarify,
                now);
    }
}
