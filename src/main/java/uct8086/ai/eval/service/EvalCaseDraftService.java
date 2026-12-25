package uct8086.ai.eval.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import uct8086.ai.auth.entity.AuthUserPrincipal;
import uct8086.ai.auth.service.CurrentUser;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.api.EvalApiModels.DraftRedaction;
import uct8086.ai.eval.api.EvalApiModels.DraftSource;
import uct8086.ai.eval.api.EvalApiModels.EvalCaseDraft;
import uct8086.ai.eval.api.EvalApiModels.EvalCaseDraftRequest;
import uct8086.ai.eval.dsl.SuiteRegistry;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalFixture;
import uct8086.ai.eval.model.TrialEvidence;
import uct8086.ai.eval.persistence.EvalTrialEntity;
import uct8086.ai.observability.TraceEventEntity;
import uct8086.ai.observability.TraceRecorder;
import uct8086.ai.persistence.MessageEntity;
import uct8086.ai.persistence.MessageMapper;
import uct8086.ai.persistence.SessionMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Generates a redacted, human-editable {@link EvalCase} draft from a production failure
 * source: an evaluation trial ({@code eval_trial.evidence_json}), a trace
 * ({@code harness_trace_event}) or a production session ({@code harness_message}).
 *
 * <p>All textual fields are passed through {@link EvalRedactor} before they enter the
 * draft; raw trace/evidence payloads are never returned to the caller and logs only
 * contain source ids, operator, generated case id, redaction counts and truncation flag.
 * The observed final output is intentionally NOT copied into {@code output_contains}
 * (a regression case encodes expected behavior, not a snapshot of a potentially wrong
 * answer).
 */
@Service
public class EvalCaseDraftService {

    private static final Logger log = LoggerFactory.getLogger(EvalCaseDraftService.class);

    public static final String SUGGESTED_SUITE_ID = EvalCustomCaseService.DEFAULT_SUITE_ID;
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final List<String> DEFAULT_CLARIFICATION_PHRASES =
            List.of("哪家公司", "指的是哪一项");
    private static final List<String> DEFAULT_QUALITY_RUBRIC = List.of(
            "准确回答用户问题，不反问已有明确上下文的追问",
            "不编造事实；引用记忆/知识库时与证据一致");
    private static final int MAX_EXPECTED_TRACE = 5;
    private static final int MAX_EXPECTED_TRACE_VALUE_CHARS = 80;
    private static final int MAX_SOURCE_QUERY_CHARS = 500;
    private static final int NAME_PROMPT_CHARS = 40;

    private final EvalStore store;
    private final TraceRecorder traceRecorder;
    private final MessageMapper messageMapper;
    private final SessionMapper sessionMapper;
    private final SuiteRegistry suiteRegistry;
    private final HarnessProperties properties;
    private final ObjectMapper objectMapper;
    private final EvalRedactor redactor;

    public EvalCaseDraftService(EvalStore store,
                                TraceRecorder traceRecorder,
                                MessageMapper messageMapper,
                                SessionMapper sessionMapper,
                                SuiteRegistry suiteRegistry,
                                HarnessProperties properties,
                                ObjectMapper objectMapper,
                                EvalRedactor redactor) {
        this.store = store;
        this.traceRecorder = traceRecorder;
        this.messageMapper = messageMapper;
        this.sessionMapper = sessionMapper;
        this.suiteRegistry = suiteRegistry;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.redactor = redactor;
    }

    /** Generate a draft for the highest-priority provided source (trial > trace > session). */
    public EvalCaseDraft generate(EvalCaseDraftRequest request, String operator) {
        String op = resolveOperator(operator);
        if (request == null
                || (isBlank(request.trialId()) && isBlank(request.traceId()) && isBlank(request.sessionId()))) {
            throw new EvalError.Validation("trialId、traceId、sessionId 至少提供一个");
        }
        SourceData data;
        if (!isBlank(request.trialId())) {
            data = fromTrial(request.trialId().trim());
        } else if (!isBlank(request.traceId())) {
            data = fromTrace(request.traceId().trim());
        } else {
            data = fromSession(request.sessionId().trim());
        }
        return buildDraft(data, op);
    }

    // ========== Source extraction: trial ==========

    private SourceData fromTrial(String trialId) {
        EvalTrialEntity entity = store.findTrial(trialId)
                .orElseThrow(() -> new EvalError.NotFound("trial 不存在: " + trialId));
        TrialEvidence evidence = parseEvidence(entity, trialId);
        if (evidence == null) {
            throw new EvalError.Validation("trial evidence 缺失或无法解析: " + trialId);
        }
        List<String> rawTurns = new ArrayList<>();
        String additionalContext = null;
        boolean clarification = false;
        LinkedHashSet<String> tools = new LinkedHashSet<>();
        String resolvedQuery = null;
        List<RewriteObservation> rewrites = new ArrayList<>();
        String firstTraceId = evidence.traceIds().stream()
                .filter(id -> !isBlank(id)).findFirst().orElse(null);

        List<TrialEvidence.TurnEvidence> turns = evidence.turns();
        for (int i = 0; i < turns.size(); i++) {
            TrialEvidence.TurnEvidence turn = turns.get(i);
            if (turn == null) {
                continue;
            }
            if (!isBlank(turn.userMessage())) {
                rawTurns.add(turn.userMessage());
            }
            if (isBlank(additionalContext) && !isBlank(turn.additionalContext())) {
                additionalContext = turn.additionalContext();
            }
            if (turn.clarification() != null) {
                clarification = true;
            }
            if (turnNeedsClarify(turn.traceEvents())) {
                clarification = true;
            }
            if (!isBlank(turn.resolvedQuery())) {
                resolvedQuery = turn.resolvedQuery();
            }
            if (turn.toolCalls() != null) {
                for (TrialEvidence.ToolCallEvidence tc : turn.toolCalls()) {
                    if (tc != null && !isBlank(tc.toolName())) {
                        tools.add(tc.toolName().trim());
                    }
                }
            }
            String eventResolved = traceAttr(turn.traceEvents(), "query_rewrite", "resolvedQuery");
            boolean hasRewriteEvent = turn.traceEvents() != null && turn.traceEvents().stream()
                    .anyMatch(e -> e != null && "query_rewrite".equals(e.stage()));
            String effectiveResolved = !isBlank(eventResolved)
                    ? eventResolved : (hasRewriteEvent ? turn.resolvedQuery() : null);
            if (!isBlank(effectiveResolved)) {
                rewrites.add(new RewriteObservation(i, turn.userMessage(), effectiveResolved));
            }
        }
        if (evidence.toolCalls() != null) {
            for (TrialEvidence.ToolCallEvidence tc : evidence.toolCalls()) {
                if (tc != null && !isBlank(tc.toolName())) {
                    tools.add(tc.toolName().trim());
                }
            }
        }
        if (rawTurns.isEmpty() && evidence.evalCase() != null) {
            for (String t : evidence.evalCase().input().effectiveTurns()) {
                if (!isBlank(t)) {
                    rawTurns.add(t);
                }
            }
        }
        if (rawTurns.isEmpty()) {
            throw new EvalError.Validation("trial 中没有可用的用户输入: " + trialId);
        }
        if (isBlank(additionalContext) && evidence.evalCase() != null) {
            additionalContext = evidence.evalCase().input().additionalContext();
        }
        if (isBlank(resolvedQuery)) {
            resolvedQuery = entity.getResolvedQuery();
        }
        EvalFixture fixture = evidence.evalCase() == null || evidence.evalCase().fixture() == null
                ? EvalFixture.empty() : evidence.evalCase().fixture();
        String sessionId = !isBlank(entity.getSessionId()) ? entity.getSessionId()
                : evidence.sessionId();
        String traceId = !isBlank(entity.getTraceId()) ? entity.getTraceId() : firstTraceId;
        String verdict = !isBlank(entity.getVerdict()) ? entity.getVerdict() : null;
        return new SourceData("trial", entity.getId(), traceId, sessionId,
                List.copyOf(rawTurns), additionalContext, verdict, clarification,
                List.copyOf(tools), resolvedQuery, List.copyOf(rewrites), fixture, false);
    }

    private TrialEvidence parseEvidence(EvalTrialEntity entity, String trialId) {
        String json = entity.getEvidenceJson();
        if (isBlank(json)) {
            return null;
        }
        try {
            return objectMapper.readValue(json, TrialEvidence.class);
        } catch (Exception e) {
            log.warn("[EVAL-DRAFT] failed to parse trial evidence trialId={}: {}",
                    trialId, e.getMessage());
            return null;
        }
    }

    // ========== Source extraction: trace ==========

    private SourceData fromTrace(String traceId) {
        List<TraceEventRow> rows = loadTraceEvents(traceId);
        if (rows.isEmpty()) {
            throw new EvalError.NotFound("trace 不存在: " + traceId);
        }
        rows.sort(Comparator
                .comparing((TraceEventRow r) -> r.entity().getCreatedAt(),
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(r -> r.entity().getId(), Comparator.nullsLast(Comparator.naturalOrder())));

        String sessionId = null;
        boolean clarification = false;
        String resolvedQuery = null;
        String observedVerdict = null;
        List<String> rawFromStart = new ArrayList<>();
        List<String> rawFromRewrite = new ArrayList<>();
        List<String> rawFromComplete = new ArrayList<>();
        List<QueryRewriteEvent> rewriteEvents = new ArrayList<>();
        LinkedHashSet<String> tools = new LinkedHashSet<>();

        for (TraceEventRow row : rows) {
            TraceEventEntity e = row.entity();
            Map<String, Object> attrs = row.attrs();
            if (isBlank(sessionId)) {
                sessionId = !isBlank(e.getSessionId()) ? e.getSessionId()
                        : getString(attrs, "sessionId");
            }
            collectToolsFromAttrs(attrs, tools);
            String stage = e.getStage() == null ? "" : e.getStage();
            if ("request.start".equals(stage)) {
                addIfPresent(rawFromStart, getString(attrs, "rawQuery"));
            } else if ("query_rewrite".equals(stage)) {
                String raw = getString(attrs, "rawQuery");
                String resolved = getString(attrs, "resolvedQuery");
                addIfPresent(rawFromRewrite, raw);
                if (!isBlank(resolved)) {
                    rewriteEvents.add(new QueryRewriteEvent(raw, resolved));
                    resolvedQuery = resolved;
                }
                if (isTruthy(attrs.get("needsClarify"))) {
                    clarification = true;
                }
            } else if ("request.complete".equals(stage)) {
                addIfPresent(rawFromComplete, getString(attrs, "rawQuery"));
                if (isTruthy(attrs.get("clarification")) || isTruthy(attrs.get("needsClarify"))) {
                    clarification = true;
                }
                String status = getString(attrs, "status");
                if (!isBlank(status)) {
                    observedVerdict = status;
                } else if (!isBlank(e.getStatus())) {
                    observedVerdict = e.getStatus();
                }
                String resolved = getString(attrs, "resolvedQuery");
                if (!isBlank(resolved)) {
                    resolvedQuery = resolved;
                }
            }
        }

        List<String> rawTurns = !rawFromStart.isEmpty() ? rawFromStart
                : (!rawFromRewrite.isEmpty() ? rawFromRewrite : rawFromComplete);
        if (!isBlank(sessionId)) {
            List<SessionSegment> segments = loadSegments(sessionId);
            List<String> fromSession = new ArrayList<>();
            for (SessionSegment segment : segments) {
                if (!isBlank(segment.userMessage())) {
                    fromSession.add(segment.userMessage());
                }
                tools.addAll(segment.toolNames());
            }
            if (rawTurns.isEmpty()) {
                rawTurns = fromSession;
            }
        }
        if (rawTurns.isEmpty()) {
            throw new EvalError.Validation("trace 中没有可用的用户输入: " + traceId);
        }
        List<RewriteObservation> rewrites = new ArrayList<>();
        for (int i = 0; i < rawTurns.size(); i++) {
            String raw = rawTurns.get(i);
            String resolved = null;
            for (QueryRewriteEvent qw : rewriteEvents) {
                if (raw != null && raw.equals(qw.rawQuery())) {
                    resolved = qw.resolvedQuery();
                    break;
                }
            }
            if (resolved == null && i < rewriteEvents.size()) {
                resolved = rewriteEvents.get(i).resolvedQuery();
            }
            if (!isBlank(resolved)) {
                rewrites.add(new RewriteObservation(i, raw, resolved));
            }
        }
        if (isBlank(resolvedQuery) && !rewriteEvents.isEmpty()) {
            resolvedQuery = rewriteEvents.get(rewriteEvents.size() - 1).resolvedQuery();
        }
        return new SourceData("trace", null, traceId, sessionId,
                List.copyOf(rawTurns), null, observedVerdict, clarification,
                List.copyOf(tools), resolvedQuery, List.copyOf(rewrites),
                EvalFixture.empty(), false);
    }

    // ========== Source extraction: session ==========

    private SourceData fromSession(String sessionId) {
        List<MessageEntity> messages = safeRecentMessages(sessionId, recentMessageLimit());
        if (messages.isEmpty()) {
            if (sessionRowExists(sessionId)) {
                throw new EvalError.Validation("会话没有消息: " + sessionId);
            }
            throw new EvalError.NotFound("session 不存在: " + sessionId);
        }
        List<SessionSegment> segments = extractSegments(messages);
        int maxTurns = Math.max(1, properties.getEval().getDraftMaxTurns());
        boolean preTruncated = false;
        if (segments.size() > maxTurns) {
            segments = segments.subList(segments.size() - maxTurns, segments.size());
            preTruncated = true;
        }
        List<String> rawTurns = new ArrayList<>();
        LinkedHashSet<String> tools = new LinkedHashSet<>();
        for (SessionSegment segment : segments) {
            if (!isBlank(segment.userMessage())) {
                rawTurns.add(segment.userMessage());
            }
            tools.addAll(segment.toolNames());
        }
        if (rawTurns.isEmpty()) {
            throw new EvalError.Validation("会话中没有用户消息: " + sessionId);
        }

        boolean clarification = false;
        String resolvedQuery = null;
        String observedVerdict = null;
        List<TraceEventRow> events = loadSessionEvents(sessionId);
        events.sort(Comparator
                .comparing((TraceEventRow r) -> r.entity().getCreatedAt(),
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(r -> r.entity().getId(), Comparator.nullsLast(Comparator.reverseOrder())));
        for (TraceEventRow row : events) {
            TraceEventEntity e = row.entity();
            Map<String, Object> attrs = row.attrs();
            String stage = e.getStage() == null ? "" : e.getStage();
            if ("query_rewrite".equals(stage)) {
                if (isBlank(resolvedQuery)) {
                    resolvedQuery = getString(attrs, "resolvedQuery");
                }
                if (isTruthy(attrs.get("needsClarify"))) {
                    clarification = true;
                }
            } else if ("request.complete".equals(stage)) {
                if (isBlank(resolvedQuery)) {
                    resolvedQuery = getString(attrs, "resolvedQuery");
                }
                if (isTruthy(attrs.get("clarification")) || isTruthy(attrs.get("needsClarify"))) {
                    clarification = true;
                }
                if (isBlank(observedVerdict)) {
                    String status = getString(attrs, "status");
                    observedVerdict = !isBlank(status) ? status
                            : (!isBlank(e.getStatus()) ? e.getStatus() : null);
                }
            }
        }
        return new SourceData("session", null, null, sessionId,
                List.copyOf(rawTurns), null, observedVerdict, clarification,
                List.copyOf(tools), resolvedQuery, List.of(), EvalFixture.empty(), preTruncated);
    }

    // ========== Draft construction ==========

    private EvalCaseDraft buildDraft(SourceData data, String operator) {
        EvalRedactor.Accumulator acc = redactor.newAccumulator();
        boolean truncated = data.preTruncated();

        String observedResolved = data.observedResolvedQuery() == null ? null : data.observedResolvedQuery();
        // Reserve this before turn redaction so counts include it regardless of truncation.
        String observedResolvedRedacted = observedResolved == null ? null : acc.redact(observedResolved);

        int maxTurns = Math.max(1, properties.getEval().getDraftMaxTurns());
        int maxTurnChars = Math.max(1, properties.getEval().getDraftMaxTurnChars());
        int maxTotalChars = Math.max(1, properties.getEval().getDraftMaxTotalChars());
        List<String> sourceTurns = data.userTurns();
        int fromIndex = 0;
        if (sourceTurns.size() > maxTurns) {
            fromIndex = sourceTurns.size() - maxTurns;
            truncated = true;
        }
        List<String> redactedTurns = new ArrayList<>();
        int totalChars = 0;
        for (int i = fromIndex; i < sourceTurns.size(); i++) {
            String raw = sourceTurns.get(i);
            if (isBlank(raw)) {
                continue;
            }
            String redacted = acc.redact(raw);
            if (codePointLength(redacted) > maxTurnChars) {
                redacted = takePrefix(redacted, maxTurnChars);
                truncated = true;
            }
            int remaining = maxTotalChars - totalChars;
            if (remaining <= 0) {
                truncated = true;
                break;
            }
            if (codePointLength(redacted) > remaining) {
                redacted = takePrefix(redacted, remaining);
                truncated = true;
            }
            totalChars += codePointLength(redacted);
            redactedTurns.add(redacted);
        }
        if (redactedTurns.isEmpty()) {
            throw new EvalError.Validation("没有可用的用户输入");
        }

        String additionalContext = isBlank(data.additionalContext())
                ? null : acc.redact(data.additionalContext());
        if (observedResolvedRedacted != null
                && codePointLength(observedResolvedRedacted) > MAX_SOURCE_QUERY_CHARS) {
            observedResolvedRedacted = takePrefix(observedResolvedRedacted, MAX_SOURCE_QUERY_CHARS);
            truncated = true;
        }

        String lastPrompt = redactedTurns.get(redactedTurns.size() - 1);
        String nameSuffix = lastPrompt.replaceAll("\\s+", " ").strip();
        if (nameSuffix.isEmpty()) {
            nameSuffix = "生产失败样本";
        }
        String name = "回归：" + takePrefix(nameSuffix, NAME_PROMPT_CHARS);
        String description = "由 " + data.type() + " 生成的生产/失败回灌草稿（原始来源已在生成时脱敏）";

        boolean observedClarification = data.observedClarification();
        List<String> outputNotContains = observedClarification
                ? DEFAULT_CLARIFICATION_PHRASES : List.of();
        List<EvalCase.TraceAssertion> expectedTrace = buildExpectedTrace(data.rewrites());
        EvalCase.Assertions assertions = new EvalCase.Assertions(
                List.of(), outputNotContains, List.of(), Boolean.TRUE, expectedTrace,
                List.of(), List.of(), List.of(), null, null, null, null, null, null, null, null);

        String caseId = generateCaseId();
        EvalCase rawCase = new EvalCase(
                caseId,
                1,
                name,
                "regression",
                "medium",
                "major",
                false,
                description,
                List.of("generated", "backfill"),
                new EvalCase.CaseInput(List.copyOf(redactedTurns), null, additionalContext),
                assertions,
                EvalCase.SafetySpec.empty(),
                DEFAULT_QUALITY_RUBRIC,
                null,
                false,
                List.of(),
                data.fixture());
        EvalCase finalCase = redactor.redactCase(rawCase, acc);
        EvalRedactor.RedactionResult redaction = acc.result();

        DraftSource source = new DraftSource(
                data.type(),
                data.trialId(),
                data.traceId(),
                data.sessionId(),
                data.observedVerdict(),
                observedClarification,
                data.observedTools(),
                observedResolvedRedacted,
                truncated);

        auditLog(source, operator, finalCase.id(), redaction.total(), truncated);
        return new EvalCaseDraft(
                SUGGESTED_SUITE_ID,
                finalCase,
                new DraftRedaction(redaction.counts(), redaction.total()),
                source);
    }

    private List<EvalCase.TraceAssertion> buildExpectedTrace(List<RewriteObservation> rewrites) {
        if (rewrites == null || rewrites.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        List<EvalCase.TraceAssertion> out = new ArrayList<>();
        for (RewriteObservation rewrite : rewrites) {
            if (out.size() >= MAX_EXPECTED_TRACE) {
                break;
            }
            if (rewrite == null || isBlank(rewrite.resolvedQuery())) {
                continue;
            }
            String value = rewrite.resolvedQuery().strip();
            if (value.isEmpty() || value.length() > MAX_EXPECTED_TRACE_VALUE_CHARS) {
                continue;
            }
            if (!isBlank(rewrite.rawUserMessage())
                    && value.equals(rewrite.rawUserMessage().strip())) {
                continue; // standalone query: no meaningful rewrite to assert
            }
            if (redactor.redact(value).changed()) {
                continue; // never assert on masked placeholder text
            }
            String key = rewrite.turnIndex() + "|" + value;
            if (!seen.add(key)) {
                continue;
            }
            out.add(new EvalCase.TraceAssertion(
                    "query_rewrite", "resolvedQuery", "contains", value, rewrite.turnIndex()));
        }
        return List.copyOf(out);
    }

    private String generateCaseId() {
        Set<String> existing = new LinkedHashSet<>();
        if (suiteRegistry != null) {
            suiteRegistry.find(SUGGESTED_SUITE_ID).ifPresent(suite -> {
                for (EvalCase c : suite.cases()) {
                    if (c != null && c.id() != null) {
                        existing.add(c.id());
                    }
                }
            });
        }
        for (int attempt = 0; attempt < 16; attempt++) {
            String id = "regression-" + UUID.randomUUID().toString().replace("-", "")
                    .substring(0, 8).toLowerCase(Locale.ROOT);
            if (!existing.contains(id)) {
                return id;
            }
        }
        return "regression-" + UUID.randomUUID().toString().replace("-", "")
                .substring(0, 12).toLowerCase(Locale.ROOT);
    }

    private void auditLog(DraftSource source, String operator, String caseId,
                          int redactionTotal, boolean truncated) {
        if ("trial".equals(source.type())) {
            log.info("[EVAL-DRAFT] source=trial trialId={} session={} operator={} caseId={} "
                            + "redactionTotal={} truncated={}",
                    source.trialId(), source.sessionId(), operator, caseId, redactionTotal, truncated);
        } else if ("trace".equals(source.type())) {
            log.info("[EVAL-DRAFT] source=trace traceId={} session={} operator={} caseId={} "
                            + "redactionTotal={} truncated={}",
                    source.traceId(), source.sessionId(), operator, caseId, redactionTotal, truncated);
        } else {
            log.info("[EVAL-DRAFT] source=session session={} operator={} caseId={} "
                            + "redactionTotal={} truncated={}",
                    source.sessionId(), operator, caseId, redactionTotal, truncated);
        }
    }

    // ========== Session / trace helpers ==========

    private List<TraceEventRow> loadTraceEvents(String traceId) {
        if (traceRecorder == null) {
            return List.of();
        }
        try {
            List<TraceEventEntity> rows = traceRecorder.findByTraceId(traceId);
            return toRows(rows);
        } catch (Exception e) {
            log.warn("[EVAL-DRAFT] failed to read trace traceId={}: {}", traceId, e.getMessage());
            return List.of();
        }
    }

    private List<TraceEventRow> loadSessionEvents(String sessionId) {
        if (traceRecorder == null) {
            return List.of();
        }
        try {
            List<TraceEventEntity> rows = traceRecorder.findBySessionId(sessionId, 100);
            return toRows(rows);
        } catch (Exception e) {
            log.warn("[EVAL-DRAFT] failed to read trace events for session={}: {}",
                    sessionId, e.getMessage());
            return List.of();
        }
    }

    private List<TraceEventRow> toRows(List<TraceEventEntity> rows) {
        if (rows == null || rows.isEmpty()) {
            return new ArrayList<>();
        }
        List<TraceEventRow> out = new ArrayList<>();
        for (TraceEventEntity row : rows) {
            if (row == null) {
                continue;
            }
            out.add(new TraceEventRow(row, parseAttrs(row)));
        }
        return out;
    }

    private Map<String, Object> parseAttrs(TraceEventEntity row) {
        if (isBlank(row.getAttributesJson())) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(row.getAttributesJson(), MAP_TYPE);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception e) {
            log.warn("[EVAL-DRAFT] failed to parse trace attributes (stage={}): {}",
                    row.getStage(), e.getMessage());
            return Map.of();
        }
    }

    private List<MessageEntity> safeRecentMessages(String sessionId, int limit) {
        if (messageMapper == null) {
            return List.of();
        }
        try {
            List<MessageEntity> rows = messageMapper.findRecentBySessionId(sessionId, limit);
            if (rows == null || rows.isEmpty()) {
                return List.of();
            }
            List<MessageEntity> sorted = new ArrayList<>(rows);
            sorted.sort(Comparator
                    .comparing(MessageEntity::getId, Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(MessageEntity::getCreatedAt,
                            Comparator.nullsLast(Comparator.naturalOrder())));
            return sorted;
        } catch (Exception e) {
            log.warn("[EVAL-DRAFT] failed to read messages for session={}: {}",
                    sessionId, e.getMessage());
            return List.of();
        }
    }

    private boolean sessionRowExists(String sessionId) {
        if (sessionMapper == null) {
            return false;
        }
        try {
            return sessionMapper.selectById(sessionId) != null;
        } catch (Exception e) {
            log.warn("[EVAL-DRAFT] failed to check session existence session={}: {}",
                    sessionId, e.getMessage());
            return false;
        }
    }

    private int recentMessageLimit() {
        int maxTurns = Math.max(1, properties.getEval().getDraftMaxTurns());
        return Math.max(50, maxTurns * 4);
    }

    private List<SessionSegment> loadSegments(String sessionId) {
        return extractSegments(safeRecentMessages(sessionId, recentMessageLimit()));
    }

    private List<SessionSegment> extractSegments(List<MessageEntity> messages) {
        List<SessionSegment> segments = new ArrayList<>();
        if (messages == null) {
            return segments;
        }
        for (MessageEntity message : messages) {
            if (message == null) {
                continue;
            }
            String role = message.getRole() == null
                    ? "" : message.getRole().trim().toUpperCase(Locale.ROOT);
            if ("USER".equals(role)) {
                if (!isBlank(message.getContent())) {
                    segments.add(new SessionSegment(message.getContent(), new ArrayList<>()));
                }
            } else if ("ASSISTANT".equals(role) || "TOOL".equals(role)) {
                if (!segments.isEmpty()) {
                    SessionSegment current = segments.get(segments.size() - 1);
                    for (String tool : extractToolNames(message.getToolCallsJson())) {
                        if (!current.toolNames().contains(tool)) {
                            current.toolNames().add(tool);
                        }
                    }
                }
            }
        }
        return segments;
    }

    private List<String> extractToolNames(String toolCallsJson) {
        if (isBlank(toolCallsJson)) {
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(toolCallsJson);
            if (root == null || !root.isArray()) {
                return List.of();
            }
            List<String> names = new ArrayList<>();
            for (JsonNode node : root) {
                if (node == null || !node.isObject()) {
                    continue;
                }
                String name = textField(node, "name");
                if (name == null) {
                    name = textField(node, "toolName");
                }
                if (!isBlank(name)) {
                    names.add(name.trim());
                }
            }
            return names;
        } catch (Exception e) {
            log.warn("[EVAL-DRAFT] failed to parse tool_calls_json: {}", e.getMessage());
            return List.of();
        }
    }

    private static String textField(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private void collectToolsFromAttrs(Map<String, Object> attrs, Set<String> tools) {
        if (attrs == null || attrs.isEmpty()) {
            return;
        }
        addToolValue(attrs.get("toolName"), tools);
        addToolValue(attrs.get("tool"), tools);
        addToolValue(attrs.get("toolCalls"), tools);
        addToolValue(attrs.get("tools"), tools);
    }

    private void addToolValue(Object value, Set<String> tools) {
        if (value == null) {
            return;
        }
        if (value instanceof CharSequence cs) {
            if (!isBlank(cs.toString())) {
                tools.add(cs.toString().trim());
            }
        } else if (value instanceof java.util.Collection<?> collection) {
            for (Object item : collection) {
                if (item instanceof CharSequence cs) {
                    if (!isBlank(cs.toString())) {
                        tools.add(cs.toString().trim());
                    }
                } else if (item instanceof Map<?, ?> map) {
                    Object name = map.get("name");
                    if (name == null) {
                        name = map.get("toolName");
                    }
                    if (name == null) {
                        name = map.get("tool");
                    }
                    if (name instanceof CharSequence cs && !isBlank(cs.toString())) {
                        tools.add(cs.toString().trim());
                    }
                }
            }
        } else if (value instanceof Map<?, ?> map) {
            Object name = map.get("name");
            if (name == null) {
                name = map.get("toolName");
            }
            if (name instanceof CharSequence cs && !isBlank(cs.toString())) {
                tools.add(cs.toString().trim());
            }
        }
    }

    private boolean turnNeedsClarify(List<TrialEvidence.TraceEventEvidence> events) {
        if (events == null) {
            return false;
        }
        for (TrialEvidence.TraceEventEvidence event : events) {
            if (event == null) {
                continue;
            }
            Map<String, Object> attrs = event.attributes();
            if (attrs == null) {
                continue;
            }
            String stage = event.stage() == null ? "" : event.stage();
            if ("query_rewrite".equals(stage) && isTruthy(attrs.get("needsClarify"))) {
                return true;
            }
            if ("request.complete".equals(stage)
                    && (isTruthy(attrs.get("clarification")) || isTruthy(attrs.get("needsClarify")))) {
                return true;
            }
        }
        return false;
    }

    private static String traceAttr(List<TrialEvidence.TraceEventEvidence> events,
                                    String stage, String attr) {
        if (events == null) {
            return null;
        }
        for (TrialEvidence.TraceEventEvidence event : events) {
            if (event != null && stage.equals(event.stage()) && event.attributes() != null) {
                Object value = event.attributes().get(attr);
                if (value instanceof CharSequence cs && !isBlank(cs.toString())) {
                    return cs.toString();
                }
            }
        }
        return null;
    }

    private static void addIfPresent(List<String> list, String value) {
        if (!isBlank(value)) {
            list.add(value);
        }
    }

    private static String getString(Map<String, Object> attrs, String key) {
        if (attrs == null) {
            return null;
        }
        Object value = attrs.get(key);
        if (value instanceof CharSequence cs && !isBlank(cs.toString())) {
            return cs.toString();
        }
        return null;
    }

    private static boolean isTruthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0.0;
        }
        if (value instanceof CharSequence cs) {
            String s = cs.toString().trim().toLowerCase(Locale.ROOT);
            return !s.isEmpty() && !"false".equals(s) && !"0".equals(s) && !"null".equals(s);
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        if (value instanceof java.util.Collection<?> collection) {
            return !collection.isEmpty();
        }
        return true;
    }

    private static String resolveOperator(String operator) {
        if (!isBlank(operator)) {
            return operator.trim();
        }
        AuthUserPrincipal principal = CurrentUser.principal();
        return principal != null && !isBlank(principal.username())
                ? principal.username() : "unknown";
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static int codePointLength(String value) {
        return value == null ? 0 : value.codePointCount(0, value.length());
    }

    private static String takePrefix(String value, int maxCodePoints) {
        if (value == null || maxCodePoints <= 0) {
            return value == null ? null : "";
        }
        if (codePointLength(value) <= maxCodePoints) {
            return value;
        }
        int end = value.offsetByCodePoints(0, maxCodePoints);
        return value.substring(0, end);
    }

    // ========== Internal records ==========

    private record SourceData(
            String type,
            String trialId,
            String traceId,
            String sessionId,
            List<String> userTurns,
            String additionalContext,
            String observedVerdict,
            boolean observedClarification,
            List<String> observedTools,
            String observedResolvedQuery,
            List<RewriteObservation> rewrites,
            EvalFixture fixture,
            boolean preTruncated
    ) {
    }

    private record RewriteObservation(int turnIndex, String rawUserMessage, String resolvedQuery) {
    }

    private record QueryRewriteEvent(String rawQuery, String resolvedQuery) {
    }

    private record TraceEventRow(TraceEventEntity entity, Map<String, Object> attrs) {
    }

    private record SessionSegment(String userMessage, List<String> toolNames) {
    }
}
