package uct8086.ai.core.conversation.understanding;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.core.config.HarnessProperties;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Single entry point for conversation understanding:
 * normalize → fast standalone path → LLM structured understanding → validate → merge
 * state → fail-open PASSTHROUGH with retrieval-subject enrichment.
 *
 * <p>Failure policy (see {@code docs/conversation.md}):
 * <ul>
 *   <li>LLM valid, confidence ≥ threshold → apply resolvedQuery + state patch ({@code LLM});</li>
 *   <li>LLM timeout / error / invalid JSON / validator failure / low confidence →
 *       {@code PASSTHROUGH}: resolvedQuery = normalized raw, previous state kept (stale
 *       pendingClarify cleared), retrievalQuery automatically prefixed with previous
 *       {@code subject}, never a rule-generated clarification;</li>
 *   <li>LLM high-confidence pendingClarify is honored only when there is genuinely no
 *       context and the input is reference-only (e.g. {@code 它呢}); otherwise cleared;</li>
 *   <li>empty / punctuation-only input may produce a generic clarification question.</li>
 * </ul>
 */
@Service
public class ConversationUnderstandingService {

    private static final Logger log = LoggerFactory.getLogger(ConversationUnderstandingService.class);

    /** Generic clarification question for empty / punctuation-only input. */
    public static final String GENERIC_EMPTY_QUERY_QUESTION = "请告诉我你的问题";
    public static final String EMPTY_QUERY_REASON = "empty_query";
    public static final int MAX_RETRIEVAL_CONTEXT_CHARS = 120;

    private static final List<String> REFERENCE_WORDS = List.of(
            "它们", "它", "这个", "那个", "这些", "那些", "这种", "那种",
            "这里", "那里", "上述", "前面", "刚才", "同样", "其", "此");
    private static final List<String> CONNECTIVES = List.of(
            "那么", "还有", "然后", "另外", "此外", "而且", "接着", "继续");
    private static final List<String> REFERENTIAL_STRIPPABLE = List.of(
            "它们", "它", "这个", "那个", "这些", "那些", "这种", "那种", "这里", "那里",
            "上述", "前面", "刚才", "同样", "那么", "还有", "然后", "另外", "此外", "而且",
            "接着", "继续", "什么", "怎么", "如何", "哪一个", "哪一", "哪", "这", "那",
            "其", "此", "该", "呢");
    private static final Pattern DEMONSTRATIVE_GAI = Pattern.compile("(?<!应)该");
    private static final Pattern ENGLISH_DEPENDENCY = Pattern.compile(
            "\\b(it|its|this|that|these|those|them|they|same|above|previous|again)\\b",
            Pattern.CASE_INSENSITIVE);

    private final HarnessProperties properties;
    private final LlmConversationUnderstander understander;
    private final UnderstandingValidator validator;

    public ConversationUnderstandingService(HarnessProperties properties,
                                            LlmConversationUnderstander understander,
                                            UnderstandingValidator validator) {
        this.properties = properties;
        this.understander = understander;
        this.validator = validator;
    }

    /**
     * Understand one turn. Never throws; any unexpected failure degrades to PASSTHROUGH.
     */
    public UnderstandingResult understand(UnderstandRequest request) {
        long start = System.currentTimeMillis();
        try {
            return doUnderstand(request, start);
        } catch (RuntimeException e) {
            String raw = request == null ? null : request.rawQuery();
            ConversationState previous = request == null || request.previousState() == null
                    ? ConversationState.empty() : request.previousState();
            String normalized = QueryNormalizer.normalize(raw);
            log.warn("[CONVERSATION-UNDERSTAND] unexpected failure, passthrough: {}", e.toString());
            return passthrough(normalized, previous, 0.0, true, "error",
                    System.currentTimeMillis() - start, Map.of(),
                    request == null ? List.of() : request.recentHistory());
        }
    }

    private UnderstandingResult doUnderstand(UnderstandRequest request, long start) {
        HarnessProperties.Conversation cfg = properties.getConversation();
        ConversationState previous = request == null || request.previousState() == null
                ? ConversationState.empty() : request.previousState();
        List<AgentMessage> history = request == null ? List.of() : request.recentHistory();
        String raw = request == null || request.rawQuery() == null ? "" : request.rawQuery();
        String normalized = QueryNormalizer.normalize(raw);

        // Empty / punctuation-only input: generic clarification (or plain passthrough when disabled).
        if (normalized.isEmpty()) {
            return handleEmptyQuery(previous, cfg, start);
        }

        if (!cfg.isEnabled()) {
            return passthrough(normalized, previous, 0.0, false, "understanding_disabled",
                    elapsed(start), Map.of(), history);
        }
        if (!cfg.isLlmEnabled()) {
            return passthrough(normalized, previous, 0.0, false, "llm_disabled",
                    elapsed(start), Map.of(), history);
        }

        // Fast stand-alone path: no prior state, no history and no conversation dependency.
        if (cfg.isFastStandaloneSkip()
                && isEmptyState(previous)
                && (history == null || history.isEmpty())
                && !hasConversationDependency(normalized)) {
            Map<String, Object> diagnostics = new LinkedHashMap<>();
            diagnostics.put("fastPath", "standalone");
            return new UnderstandingResult(
                    normalized,
                    normalized,
                    previous,
                    false,
                    UnderstandingResult.Source.FAST_STANDALONE,
                    1.0,
                    false,
                    null,
                    elapsed(start),
                    diagnostics);
        }

        LlmConversationUnderstander.UnderstandResponse response;
        try {
            response = understander.understand(request);
        } catch (RuntimeException e) {
            log.warn("[CONVERSATION-UNDERSTAND] understander threw, passthrough: {}", e.toString());
            response = LlmConversationUnderstander.UnderstandResponse.failed("llm_error", 0L, null);
        }
        if (response == null || !response.parsed()) {
            String reason = response == null || response.errorReason() == null
                    ? "invalid_response" : response.errorReason();
            Map<String, Object> diagnostics = diagnostics(
                    response == null ? null : response.model(),
                    response == null ? null : response.latencyMs());
            return passthrough(normalized, previous, 0.0, true, reason, elapsed(start),
                    diagnostics, history);
        }

        UnderstandingValidator.ValidationOutcome outcome = validator.validate(response.root());
        if (!outcome.valid()) {
            Map<String, Object> diagnostics = diagnostics(response.model(), response.latencyMs());
            return passthrough(normalized, previous, 0.0, true, outcome.reason(),
                    elapsed(start), diagnostics, history);
        }

        LlmUnderstanding understanding = outcome.understanding();
        double threshold = cfg.getConfidenceThreshold();
        if (understanding.confidence() < threshold) {
            Map<String, Object> diagnostics = diagnostics(response.model(), response.latencyMs());
            return passthrough(normalized, previous, understanding.confidence(), true,
                    "low_confidence", elapsed(start), diagnostics, history);
        }

        LlmUnderstanding effective = understanding;
        if (effective.pendingClarify() != null
                && !allowPendingClarify(cfg, normalized, previous, history)) {
            log.debug("[CONVERSATION-UNDERSTAND] clearing disallowed pendingClarify raw='{}'", raw);
            effective = effective.withPendingClarify(null);
        }

        ConversationState next = ConversationStateMerger.merge(
                previous, effective, normalized, Instant.now());
        String resolved = effective.resolvedQuery().trim();
        boolean rewritten = !resolved.equals(normalized);
        String retrieval = buildRetrievalQuery(resolved, next, cfg.isRetrievalSubjectEnrichment(), history);
        Map<String, Object> diagnostics = diagnostics(response.model(), response.latencyMs());
        diagnostics.put("pendingClarify", next.pendingClarify() != null);
        String fallback = retrievalFallbackSource(resolved, retrieval, next, history);
        if (fallback != null) {
            diagnostics.put("retrievalFallback", fallback);
        }
        return new UnderstandingResult(
                resolved,
                retrieval,
                next,
                rewritten,
                UnderstandingResult.Source.LLM,
                understanding.confidence(),
                false,
                null,
                elapsed(start),
                diagnostics);
    }

    private UnderstandingResult handleEmptyQuery(ConversationState previous,
                                                 HarnessProperties.Conversation cfg,
                                                 long start) {
        Instant now = Instant.now();
        ConversationState state;
        if (cfg.isPendingClarifyEnabled()) {
            state = ConversationStateMerger.withPendingClarify(
                    previous, GENERIC_EMPTY_QUERY_QUESTION, EMPTY_QUERY_REASON, now);
        } else {
            state = ConversationStateMerger.passthrough(previous, now);
        }
        Map<String, Object> diagnostics = new LinkedHashMap<>();
        diagnostics.put("emptyQuery", true);
        return new UnderstandingResult(
                "",
                "",
                state,
                false,
                UnderstandingResult.Source.PASSTHROUGH,
                0.0,
                false,
                EMPTY_QUERY_REASON,
                elapsed(start),
                diagnostics);
    }

    private UnderstandingResult passthrough(String normalized,
                                            ConversationState previous,
                                            double confidence,
                                            boolean degraded,
                                            String errorReason,
                                            long elapsedMs,
                                            Map<String, Object> diagnostics,
                                            List<AgentMessage> history) {
        Instant now = Instant.now();
        ConversationState state = ConversationStateMerger.passthrough(previous, now);
        String retrieval = buildRetrievalQuery(
                normalized, state,
                properties.getConversation().isRetrievalSubjectEnrichment(), history);
        Map<String, Object> diag = new LinkedHashMap<>(diagnostics == null ? Map.of() : diagnostics);
        String fallback = retrievalFallbackSource(normalized, retrieval, state, history);
        if (fallback != null) {
            diag.put("retrievalFallback", fallback);
        }
        return new UnderstandingResult(
                normalized,
                retrieval,
                state,
                false,
                UnderstandingResult.Source.PASSTHROUGH,
                confidence,
                degraded,
                errorReason,
                elapsedMs,
                diag);
    }

    // ========== Pure-ish helpers (package-visible for tests) ==========

    /** True when the state has no topic/intent/slots/topicStack/pendingClarify. */
    public static boolean isEmptyState(ConversationState state) {
        if (state == null) {
            return true;
        }
        return blank(state.topic())
                && blank(state.intent())
                && (state.slots() == null || state.slots().isEmpty())
                && (state.topicStack() == null || state.topicStack().isEmpty())
                && state.pendingClarify() == null;
    }

    /**
     * Domain-independent conversation-dependency heuristic: pronouns/references,
     * sentence-final {@code 呢}, follow-up connectives and English references.
     */
    static boolean hasConversationDependency(String normalized) {
        if (normalized == null || normalized.isBlank()) {
            return false;
        }
        if (normalized.endsWith("呢")) {
            return true;
        }
        if (normalized.startsWith("那")) {
            return true;
        }
        for (String word : REFERENCE_WORDS) {
            if (normalized.contains(word)) {
                return true;
            }
        }
        for (String word : CONNECTIVES) {
            if (normalized.contains(word)) {
                return true;
            }
        }
        if (DEMONSTRATIVE_GAI.matcher(normalized).find()) {
            return true;
        }
        return ENGLISH_DEPENDENCY.matcher(normalized).find();
    }

    /**
     * Whether a model-proposed pendingClarify may be surfaced. Only genuinely
     * context-free reference-only inputs (e.g. {@code 它呢}) are eligible; with any
     * state or history the layer never asks for clarification.
     */
    static boolean allowPendingClarify(HarnessProperties.Conversation cfg,
                                       String normalized,
                                       ConversationState previous,
                                       List<AgentMessage> history) {
        if (cfg == null || !cfg.isPendingClarifyEnabled()) {
            return false;
        }
        boolean noContext = isEmptyState(previous) && (history == null || history.isEmpty());
        return noContext && isReferentialOnly(normalized);
    }

    static boolean isReferentialOnly(String normalized) {
        if (normalized == null || normalized.isBlank()) {
            return false;
        }
        String s = normalized.trim();
        if (s.length() > 24) {
            return false;
        }
        boolean hasReference = s.endsWith("呢")
                || s.startsWith("那")
                || containsAny(s, REFERENCE_WORDS)
                || DEMONSTRATIVE_GAI.matcher(s).find();
        if (!hasReference) {
            return false;
        }
        String remainder = s;
        for (String token : REFERENTIAL_STRIPPABLE) {
            remainder = remainder.replace(token, "");
        }
        remainder = remainder.replaceAll("[\\s?!.~,;:，。？！、～；：…]", "");
        return remainder.isEmpty();
    }

    /**
     * Retrieval-only query: when subject enrichment is enabled and the state carries a
     * non-empty {@code subject} not already present in {@code resolvedQuery}, prefix it
     * (e.g. {@code 爱心假呢 → 星巴克 爱心假呢}) so memory/RAG keyword and vector search still
     * hit the subject-scoped memory even after an LLM failure. When no subject is present
     * (e.g. a previous turn failed before persisting state), the latest non-current user
     * history message (bounded to {@value #MAX_RETRIEVAL_CONTEXT_CHARS} chars) is used as
     * retrieval context instead (e.g. {@code 怎么申请 → 星巴克年假有几天？ 怎么申请}).
     */
    public static String buildRetrievalQuery(String resolvedQuery,
                                             ConversationState state,
                                             boolean enrichSubject) {
        return buildRetrievalQuery(resolvedQuery, state, enrichSubject, List.of());
    }

    /** Full variant with recent history fallback when {@code state.subject} is absent. */
    public static String buildRetrievalQuery(String resolvedQuery,
                                             ConversationState state,
                                             boolean enrichSubject,
                                             List<AgentMessage> recentHistory) {
        String resolved = resolvedQuery == null ? "" : resolvedQuery.trim();
        if (!enrichSubject || resolved.isEmpty()) {
            return resolved;
        }
        if (state != null) {
            String subject = state.slotValue(ConversationState.SLOT_SUBJECT);
            if (subject != null && !subject.isBlank()) {
                subject = subject.trim();
                if (resolved.contains(subject)) {
                    return resolved;
                }
                return subject + " " + resolved;
            }
        }
        String historyContext = latestUserHistoryContext(recentHistory, resolved);
        if (historyContext != null) {
            return historyContext + " " + resolved;
        }
        return resolved;
    }

    /** Latest non-current user history message, trimmed and bounded, or {@code null}. */
    static String latestUserHistoryContext(List<AgentMessage> history, String resolvedQuery) {
        if (history == null || history.isEmpty()) {
            return null;
        }
        String resolved = resolvedQuery == null ? "" : resolvedQuery.trim();
        String normalizedResolved = QueryNormalizer.normalize(resolved);
        for (int i = history.size() - 1; i >= 0; i--) {
            AgentMessage message = history.get(i);
            if (message == null || message.role() != AgentMessage.Role.USER
                    || message.content() == null) {
                continue;
            }
            String candidate = message.content().trim();
            if (candidate.isEmpty()) {
                continue;
            }
            if (candidate.length() > MAX_RETRIEVAL_CONTEXT_CHARS) {
                candidate = candidate.substring(0, MAX_RETRIEVAL_CONTEXT_CHARS).trim();
                if (candidate.isEmpty()) {
                    continue;
                }
            }
            if (candidate.equals(resolved)
                    || QueryNormalizer.normalize(candidate).equals(normalizedResolved)) {
                continue;
            }
            if (!resolved.isEmpty() && resolved.contains(candidate)) {
                continue;
            }
            return candidate;
        }
        return null;
    }

    /** Which fallback enriched the retrieval query: {@code subject}, {@code history} or null. */
    static String retrievalFallbackSource(String resolvedQuery, String retrievalQuery,
                                          ConversationState state, List<AgentMessage> history) {
        String resolved = resolvedQuery == null ? "" : resolvedQuery.trim();
        String retrieval = retrievalQuery == null ? "" : retrievalQuery.trim();
        if (retrieval.isEmpty() || retrieval.equals(resolved)) {
            return null;
        }
        if (state != null) {
            String subject = state.slotValue(ConversationState.SLOT_SUBJECT);
            if (subject != null && !subject.isBlank()) {
                String trimmed = subject.trim();
                if (retrieval.startsWith(trimmed + " ") || retrieval.equals(trimmed)) {
                    return "subject";
                }
            }
        }
        String historyContext = latestUserHistoryContext(history, resolved);
        if (historyContext != null && retrieval.startsWith(historyContext + " ")) {
            return "history";
        }
        return null;
    }

    private static boolean containsAny(String text, List<String> tokens) {
        for (String token : tokens) {
            if (text.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Object> diagnostics(String model, Long llmLatencyMs) {
        Map<String, Object> diagnostics = new LinkedHashMap<>();
        if (model != null && !model.isBlank()) {
            diagnostics.put("model", model);
        }
        if (llmLatencyMs != null) {
            diagnostics.put("llmLatencyMs", llmLatencyMs);
        }
        return diagnostics;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static long elapsed(long start) {
        return Math.max(0L, System.currentTimeMillis() - start);
    }
}
