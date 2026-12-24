package uct8086.ai.core.conversation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.core.config.HarnessProperties;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Hybrid query rewriter: rule fast path first, LLM fallback only when rules cannot
 * resolve the input.
 *
 * <p>Decision order:
 * <ol>
 *   <li>When {@code rewriteLlmEnabled=false}, behave exactly like the pure rule rewriter
 *       (the LLM is never called).</li>
 *   <li>Run {@link RuleBasedRewriter}. If it clearly matched — a rewrite happened
 *       ({@code rewritten=true}), or the state changed (explicit slots/intent/topic/
 *       topicStack) without a pending clarification — return the rule result without
 *       calling the LLM (zero cost).</li>
 *   <li>When the previous state is empty, there is no recent history, the rule result
 *       neither clarified nor rewrote, and the query {@link #looksStandalone(String) has
 *       no conversation-dependency signal}, return the rule result without calling the
 *       LLM ({@code reason=standalone_query}).</li>
 *   <li>Otherwise (standalone/unchanged rule result, or a rule
 *       {@code pendingClarify} such as {@code unresolved_reference} /
 *       {@code missing_context}) call {@link LlmBasedRewriter}.</li>
 *   <li>Accept the LLM result when it succeeded or returned a low-confidence
 *       clarification (raw query + previous state + {@code pendingClarify}). On any
 *       LLM failure (exception/timeout/invalid JSON/validation failure) fall back to
 *       the rule result so the conversation never errors out.</li>
 * </ol>
 */
@Component
@Primary
public class HybridQueryRewriter implements QueryRewriter {

    private static final Logger log = LoggerFactory.getLogger(HybridQueryRewriter.class);

    /**
     * References, sentence-final ellipsis/follow-up markers and connectives that make a
     * query dependent on the previous conversation turn. A query containing none of
     * these (and asked without any prior state/history) is treated as a standalone,
     * complete question and never sent to the LLM rewriter.
     */
    private static final List<String> DEPENDENCY_WORDS = List.of(
            // pronouns / references
            "它", "它们", "这个", "那个", "这些", "那些", "这种", "那种", "这里", "那里",
            "上述", "前面", "刚才", "同样", "此", "其",
            // connectives / follow-up openers
            "那么", "那", "还有", "然后", "另外", "此外", "而且", "接着", "继续");

    /** {@code 该} as a demonstrative, excluding {@code 应该}. */
    private static final Pattern DEMONSTRATIVE_GAI = Pattern.compile("(?<!应)该");

    /** English references/follow-up markers (word-bounded to avoid matching substrings). */
    private static final Pattern ENGLISH_DEPENDENCY = Pattern.compile(
            "\\b(it|its|this|that|these|those|them|they|same|above|previous|again)\\b",
            Pattern.CASE_INSENSITIVE);

    private final RuleBasedRewriter ruleRewriter;
    private final LlmBasedRewriter llmRewriter;
    private final HarnessProperties properties;

    public HybridQueryRewriter(RuleBasedRewriter ruleRewriter,
                               LlmBasedRewriter llmRewriter,
                               HarnessProperties properties) {
        this.ruleRewriter = ruleRewriter;
        this.llmRewriter = llmRewriter;
        this.properties = properties;
    }

    @Override
    public QueryRewriteResult rewrite(String rawQuery, ConversationState state) {
        return rewrite(rawQuery, state, List.of());
    }

    @Override
    public QueryRewriteResult rewrite(String rawQuery, ConversationState state, List<AgentMessage> recentHistory) {
        ConversationState prev = state != null ? state : ConversationState.empty();
        QueryRewriteResult ruleResult = ruleRewriter.rewrite(rawQuery, prev, recentHistory);
        String raw = rawQuery == null ? "" : rawQuery.trim();

        if (!properties.isRewriteLlmEnabled()) {
            log.info("[QUERY-REWRITE-LLM] skipped raw='{}' resolved='{}' reason=llm_disabled",
                    raw, ruleResult.resolvedQuery());
            return ruleResult;
        }
        if (raw.isEmpty()) {
            return ruleResult;
        }
        if (isRuleHit(ruleResult, prev, rawQuery)) {
            log.info("[QUERY-REWRITE-LLM] skipped raw='{}' resolved='{}' reason=rule_hit",
                    raw, ruleResult.resolvedQuery());
            return ruleResult;
        }
        if (isStandaloneFastPath(rawQuery, prev, recentHistory, ruleResult)) {
            log.info("[QUERY-REWRITE-LLM] skipped raw='{}' resolved='{}' reason=standalone_query",
                    raw, ruleResult.resolvedQuery());
            return ruleResult;
        }

        LlmBasedRewriter.LlmRewriteOutcome outcome = llmRewriter.tryRewrite(rawQuery, prev, recentHistory);
        if (outcome.status() == LlmBasedRewriter.Status.FALLBACK) {
            log.warn("[QUERY-REWRITE-HYBRID] LLM failed, falling back to rule result. raw='{}' ruleResolved='{}' reason={}",
                    raw, ruleResult.resolvedQuery(), outcome.fallbackReason());
            return ruleResult;
        }
        log.info("[QUERY-REWRITE-HYBRID] using LLM result raw='{}' resolved='{}' status={} confidence={}",
                raw, outcome.result().resolvedQuery(), outcome.status(), outcome.confidence());
        return outcome.result();
    }

    /**
     * A rule result counts as an explicit hit when it resolves a clarification-free
     * rewrite, changes conversation state relative to the previous state, or the raw
     * query carries an explicit recognized slot/intent/topic/pronoun signal.
     */
    private boolean isRuleHit(QueryRewriteResult ruleResult, ConversationState prev, String rawQuery) {
        if (ruleResult == null || ruleResult.state() == null) {
            return false;
        }
        if (ruleResult.needsClarification()) {
            return false;
        }
        if (ruleResult.rewritten()) {
            return true;
        }
        ConversationState next = ruleResult.state();
        if (!Objects.equals(prev.topic(), next.topic())
                || !Objects.equals(prev.intent(), next.intent())
                || !Objects.equals(prev.slots(), next.slots())
                || !Objects.equals(prev.topicStack(), next.topicStack())) {
            return true;
        }
        return ruleRewriter.hasExplicitSignal(rawQuery);
    }

    private static boolean isStandaloneFastPath(String rawQuery, ConversationState prev,
                                                List<AgentMessage> recentHistory,
                                                QueryRewriteResult ruleResult) {
        if (ruleResult == null || ruleResult.needsClarification() || ruleResult.rewritten()) {
            return false;
        }
        if (!isEmptyState(prev)) {
            return false;
        }
        if (recentHistory != null && !recentHistory.isEmpty()) {
            // Recent messages are conversation context; keep the LLM fallback so
            // history-based resolution (e.g. an earlier "我在北京") still works.
            return false;
        }
        return looksStandalone(rawQuery);
    }

    static boolean isEmptyState(ConversationState state) {
        if (state == null) {
            return true;
        }
        return state.topic() == null
                && state.intent() == null
                && (state.slots() == null || state.slots().isEmpty())
                && (state.topicStack() == null || state.topicStack().isEmpty())
                && state.pendingClarify() == null;
    }

    /**
     * Pure heuristic: whether {@code rawQuery} reads as a complete standalone question
     * with no pronoun/reference, sentence-final ellipsis ({@code 呢}) or discourse
     * connective that would require the previous turn to interpret.
     */
    static boolean looksStandalone(String rawQuery) {
        String raw = rawQuery == null ? "" : rawQuery.trim();
        if (raw.isEmpty()) {
            return false;
        }
        String withoutTrailingPunctuation = raw;
        while (!withoutTrailingPunctuation.isEmpty()) {
            char c = withoutTrailingPunctuation.charAt(withoutTrailingPunctuation.length() - 1);
            if (Character.isWhitespace(c) || "？?。.!！，,；;：:".indexOf(c) >= 0) {
                withoutTrailingPunctuation = withoutTrailingPunctuation.substring(
                        0, withoutTrailingPunctuation.length() - 1);
            } else {
                break;
            }
        }
        if (withoutTrailingPunctuation.endsWith("呢")) {
            return false;
        }
        for (String word : DEPENDENCY_WORDS) {
            if (raw.contains(word)) {
                return false;
            }
        }
        if (DEMONSTRATIVE_GAI.matcher(raw).find()) {
            return false;
        }
        return !ENGLISH_DEPENDENCY.matcher(raw).find();
    }
}
