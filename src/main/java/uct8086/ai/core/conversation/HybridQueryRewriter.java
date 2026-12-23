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
}
