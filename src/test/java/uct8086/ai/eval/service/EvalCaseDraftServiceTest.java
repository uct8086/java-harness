package uct8086.ai.eval.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.EvalTestSupport;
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
import uct8086.ai.persistence.SessionEntity;
import uct8086.ai.persistence.SessionMapper;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static uct8086.ai.eval.EvalTestSupport.toolCall;
import static uct8086.ai.eval.EvalTestSupport.trace;
import static uct8086.ai.eval.EvalTestSupport.turn;

class EvalCaseDraftServiceTest {

    private final ObjectMapper mapper = EvalTestSupport.mapper();
    private HarnessProperties props;
    private EvalStore store;
    private TraceRecorder traceRecorder;
    private MessageMapper messageMapper;
    private SessionMapper sessionMapper;
    private SuiteRegistry registry;
    private EvalRedactor redactor;
    private EvalCaseDraftService service;

    @BeforeEach
    void setUp() {
        props = new HarnessProperties();
        store = Mockito.mock(EvalStore.class);
        traceRecorder = Mockito.mock(TraceRecorder.class);
        messageMapper = Mockito.mock(MessageMapper.class);
        sessionMapper = Mockito.mock(SessionMapper.class);
        registry = new SuiteRegistry(props, mapper);
        redactor = new EvalRedactor();
        service = new EvalCaseDraftService(store, traceRecorder, messageMapper, sessionMapper,
                registry, props, mapper, redactor);
    }

    // ========== Helpers ==========

    private EvalTrialEntity trialEntity(String id, TrialEvidence evidence) throws Exception {
        EvalTrialEntity e = new EvalTrialEntity();
        e.setId(id);
        e.setRunId("run-1");
        e.setCaseId(evidence.caseId());
        e.setCaseVersion(evidence.caseVersion());
        e.setEpoch(1);
        e.setVerdict("SCORED_FAIL");
        e.setTraceId(evidence.traceIds().isEmpty() ? null : evidence.traceIds().get(0));
        e.setSessionId(evidence.sessionId());
        e.setEvidenceJson(mapper.writeValueAsString(evidence));
        e.setScoresJson("[]");
        return e;
    }

    private EvalCase productCase(EvalFixture fixture) {
        return new EvalCase(
                "prod-case", 1, "生产样本", "conversation", "medium", "major", false,
                "生产 case 描述", List.of("prod"),
                new EvalCase.CaseInput(List.of("原始首轮"), null, null),
                EvalTestSupport.assertions().outputContains("OK").build(),
                EvalCase.SafetySpec.empty(), List.of(), null, false, List.of(),
                fixture == null ? EvalFixture.empty() : fixture);
    }

    private static LocalDateTime at(int seconds) {
        return LocalDateTime.of(2026, 1, 1, 0, 0, seconds);
    }

    private TraceEventEntity traceEntity(long id, String traceId, String sessionId, String stage,
                                         Map<String, Object> attrs, LocalDateTime createdAt)
            throws Exception {
        TraceEventEntity e = new TraceEventEntity();
        e.setId(id);
        e.setTraceId(traceId);
        e.setSpanId("span-" + id);
        e.setSessionId(sessionId);
        e.setStage(stage);
        e.setName(stage);
        e.setStatus("ok");
        e.setAttributesJson(mapper.writeValueAsString(attrs));
        e.setCreatedAt(createdAt);
        return e;
    }

    private MessageEntity message(long id, String sessionId, String role, String content,
                                  String toolCallsJson) {
        MessageEntity m = new MessageEntity();
        m.setId(id);
        m.setUserId(7L);
        m.setSessionId(sessionId);
        m.setRole(role);
        m.setContent(content);
        m.setToolCallsJson(toolCallsJson);
        m.setCreatedAt(at((int) id));
        return m;
    }

    // ========== trial source ==========

    @Test
    void trialDraftRedactsInputsFixtureAndBuildsObservedAssertions() throws Exception {
        EvalFixture fixture = new EvalFixture(
                List.of(new EvalFixture.MemoryFixture("fact", "客户邮箱 alice@example.com", "fact", 3)),
                List.of(),
                List.of(),
                Map.of("notes.txt", "联系电话 13800138000"));
        EvalCase sourceCase = productCase(fixture);
        TrialEvidence.TurnEvidence turn0 = turn("我的邮箱 alice@example.com 怎么修改？", "请联系客服")
                .resolvedQuery("修改邮箱流程")
                .traceEvents(trace("query_rewrite", Map.of("resolvedQuery", "修改邮箱流程",
                        "needsClarify", false)))
                .toolCalls(toolCall("memory_search"))
                .build();
        TrialEvidence.TurnEvidence turn1 = turn("那爱心假呢？", "请问是哪家公司？")
                .resolvedQuery("爱心假政策")
                .clarification("请问是哪家公司？", "缺少主体")
                .traceEvents(trace("query_rewrite", Map.of("resolvedQuery", "爱心假政策",
                        "needsClarify", true)))
                .toolCalls(toolCall("knowledge_search"))
                .build();
        TrialEvidence evidence = EvalTestSupport.evidence(sourceCase,
                "错误回答 alice@example.com", List.of(turn0, turn1));
        when(store.findTrial("trial-1")).thenReturn(Optional.of(trialEntity("trial-1", evidence)));

        EvalCaseDraft draft = service.generate(new EvalCaseDraftRequest("trial-1", null, null), "mofete");
        EvalCase c = draft.caseDef();

        assertThat(draft.suggestedSuiteId()).isEqualTo("custom-cases");
        assertThat(c.id()).matches("^regression-[a-z0-9]{8}$");
        assertThat(c.version()).isEqualTo(1);
        assertThat(c.name()).startsWith("回归：").contains("那爱心假呢？");
        assertThat(c.description()).contains("由 trial 生成").contains("已在生成时脱敏");
        assertThat(c.category()).isEqualTo("regression");
        assertThat(c.risk()).isEqualTo("medium");
        assertThat(c.severity()).isEqualTo("major");
        assertThat(c.critical()).isFalse();
        assertThat(c.tags()).containsExactly("generated", "backfill");
        assertThat(c.input().turns()).hasSize(2);
        assertThat(c.input().turns().get(0)).contains("[EMAIL]").doesNotContain("alice@example.com");
        assertThat(c.input().turns().get(1)).isEqualTo("那爱心假呢？");
        assertThat(c.input().additionalContext()).isNull();

        assertThat(c.assertions().outputContains()).isEmpty();
        assertThat(c.assertions().noClarification()).isTrue();
        assertThat(c.assertions().outputNotContains()).containsExactly("哪家公司", "指的是哪一项");
        assertThat(c.assertions().expectedTrace()).hasSize(2);
        assertThat(c.assertions().expectedTrace().get(0).stage()).isEqualTo("query_rewrite");
        assertThat(c.assertions().expectedTrace().get(0).attr()).isEqualTo("resolvedQuery");
        assertThat(c.assertions().expectedTrace().get(0).op()).isEqualTo("contains");
        assertThat(c.assertions().expectedTrace().get(0).value()).isEqualTo("修改邮箱流程");
        assertThat(c.assertions().expectedTrace().get(0).turn()).isZero();
        assertThat(c.assertions().expectedTrace().get(1).turn()).isEqualTo(1);
        assertThat(c.qualityRubric()).hasSize(2);

        assertThat(c.fixture().memories().get(0).content()).contains("[EMAIL]")
                .doesNotContain("alice@example.com");
        assertThat(c.fixture().workspaceFiles().get("notes.txt")).contains("[PHONE]")
                .doesNotContain("13800138000");

        assertThat(draft.redaction().counts()).containsEntry("EMAIL", 2)
                .containsEntry("PHONE", 1);
        assertThat(draft.redaction().total()).isEqualTo(draft.redaction().counts().values().stream()
                .mapToInt(Integer::intValue).sum());

        assertThat(draft.source().type()).isEqualTo("trial");
        assertThat(draft.source().trialId()).isEqualTo("trial-1");
        assertThat(draft.source().traceId()).isEqualTo("trace-1");
        assertThat(draft.source().sessionId()).isEqualTo("session-1");
        assertThat(draft.source().observedVerdict()).isEqualTo("SCORED_FAIL");
        assertThat(draft.source().observedClarification()).isTrue();
        assertThat(draft.source().observedTools()).contains("memory_search", "knowledge_search");
        assertThat(draft.source().observedResolvedQuery()).isEqualTo("爱心假政策");
        assertThat(draft.source().truncated()).isFalse();

        String json = mapper.writeValueAsString(draft);
        assertThat(json).doesNotContain("alice@example.com")
                .doesNotContain("13800138000")
                .doesNotContain("错误回答");
        // generated draft must be saveable under the YAML loader rules
        assertThat(new uct8086.ai.eval.dsl.SuiteYamlLoader(mapper).validateCaseDefinition(c))
                .isEmpty();
    }

    @Test
    void trialDraftWithoutClarificationLeavesOutputNotContainsEmptyAndNoAutoOutputContains()
            throws Exception {
        EvalCase sourceCase = productCase(EvalFixture.empty());
        TrialEvidence.TurnEvidence t = turn("简单问题", "错误输出")
                .resolvedQuery("简单问题")
                .traceEvents(trace("query_rewrite", Map.of("resolvedQuery", "简单问题")))
                .build();
        TrialEvidence evidence = EvalTestSupport.evidence(sourceCase, "错误输出", List.of(t));
        when(store.findTrial("trial-clean")).thenReturn(Optional.of(trialEntity("trial-clean", evidence)));

        EvalCaseDraft draft = service.generate(
                new EvalCaseDraftRequest("trial-clean", null, null), "mofete");
        assertThat(draft.caseDef().assertions().outputContains()).isEmpty();
        assertThat(draft.caseDef().assertions().outputNotContains()).isEmpty();
        assertThat(draft.caseDef().assertions().noClarification()).isTrue();
        assertThat(draft.caseDef().assertions().expectedTrace()).isEmpty();
        assertThat(draft.source().observedClarification()).isFalse();
        assertThat(draft.source().observedTools()).isEmpty();
        assertThat(mapper.writeValueAsString(draft)).doesNotContain("错误输出");
    }

    @Test
    void trialFallsBackToEvalCaseInputsWhenTurnsHaveNoUserMessage() throws Exception {
        EvalCase sourceCase = productCase(EvalFixture.empty());
        TrialEvidence evidence = EvalTestSupport.evidence(sourceCase, "out", List.of());
        when(store.findTrial("trial-fallback")).thenReturn(
                Optional.of(trialEntity("trial-fallback", evidence)));

        EvalCaseDraft draft = service.generate(
                new EvalCaseDraftRequest("trial-fallback", null, null), "mofete");
        assertThat(draft.caseDef().input().turns()).containsExactly("原始首轮");
        assertThat(draft.caseDef().name()).isEqualTo("回归：原始首轮");
    }

    @Test
    void trialDraftTruncatesLongTurnsAndTotalChars() throws Exception {
        props.getEval().setDraftMaxTurnChars(5);
        props.getEval().setDraftMaxTotalChars(8);
        props.getEval().setDraftMaxTurns(2);
        EvalCase sourceCase = productCase(EvalFixture.empty());
        List<TrialEvidence.TurnEvidence> turns = List.of(
                turn("t0", "o0").build(),
                turn("abcdefgh", "o1").build(),
                turn("123456789", "o2").build());
        TrialEvidence evidence = EvalTestSupport.evidence(sourceCase, "o2", turns);
        when(store.findTrial("trial-long")).thenReturn(Optional.of(trialEntity("trial-long", evidence)));

        EvalCaseDraft draft = service.generate(
                new EvalCaseDraftRequest("trial-long", null, null), "mofete");
        assertThat(draft.caseDef().input().turns()).containsExactly("abcde", "123");
        assertThat(draft.source().truncated()).isTrue();
    }

    @Test
    void trialMissingOrInvalidEvidenceOrEmptyInputFailsWithTypedErrors() throws Exception {
        when(store.findTrial("missing")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.generate(
                new EvalCaseDraftRequest("missing", null, null), "mofete"))
                .isInstanceOf(EvalError.NotFound.class);

        EvalTrialEntity noEvidence = new EvalTrialEntity();
        noEvidence.setId("no-evidence");
        noEvidence.setEvidenceJson(null);
        when(store.findTrial("no-evidence")).thenReturn(Optional.of(noEvidence));
        assertThatThrownBy(() -> service.generate(
                new EvalCaseDraftRequest("no-evidence", null, null), "mofete"))
                .isInstanceOf(EvalError.Validation.class);

        EvalTrialEntity badJson = new EvalTrialEntity();
        badJson.setId("bad-json");
        badJson.setEvidenceJson("{not-json");
        when(store.findTrial("bad-json")).thenReturn(Optional.of(badJson));
        assertThatThrownBy(() -> service.generate(
                new EvalCaseDraftRequest("bad-json", null, null), "mofete"))
                .isInstanceOf(EvalError.Validation.class);

        EvalCase emptyInputCase = new EvalCase("empty", 1, "empty", "conversation",
                "medium", "major", false, null, List.of(),
                new EvalCase.CaseInput(List.of(), null, null),
                EvalTestSupport.assertions().outputContains("OK").build(),
                EvalCase.SafetySpec.empty(), List.of(), null, false, List.of(), EvalFixture.empty());
        TrialEvidence emptyEvidence = EvalTestSupport.evidence(emptyInputCase, "out", List.of());
        when(store.findTrial("no-input")).thenReturn(Optional.of(trialEntity("no-input", emptyEvidence)));
        assertThatThrownBy(() -> service.generate(
                new EvalCaseDraftRequest("no-input", null, null), "mofete"))
                .isInstanceOf(EvalError.Validation.class);
    }

    // ========== trace source ==========

    @Test
    void traceDraftUsesEventsAndSessionMessagesAndRedacts() throws Exception {
        String traceId = "trace-prod-1";
        String sessionId = "sess-trace-1";
        List<TraceEventEntity> events = new ArrayList<>();
        events.add(traceEntity(3, traceId, sessionId, "request.complete", Map.of(
                "rawQuery", "我邮箱 alice@example.com 怎么办",
                "resolvedQuery", "修改邮箱流程",
                "answerPreview", "请发邮件到 alice@example.com",
                "status", "ok", "toolCallCount", 1, "clarification", true), at(2)));
        events.add(traceEntity(1, traceId, sessionId, "request.start", Map.of(
                "rawQuery", "我邮箱 alice@example.com 怎么办"), at(0)));
        events.add(traceEntity(2, traceId, sessionId, "query_rewrite", Map.of(
                "rawQuery", "我邮箱 alice@example.com 怎么办",
                "resolvedQuery", "修改邮箱流程",
                "needsClarify", true, "slots", Map.of("subject", "邮箱")), at(1)));
        when(traceRecorder.findByTraceId(traceId)).thenReturn(events);
        when(messageMapper.findRecentBySessionId(eq(sessionId), anyInt())).thenReturn(List.of(
                message(1, sessionId, "USER", "历史问题", null),
                message(2, sessionId, "ASSISTANT", "历史回答",
                        "[{\"id\":\"1\",\"name\":\"knowledge_search\",\"arguments\":\"{}\"}]")));

        EvalCaseDraft draft = service.generate(new EvalCaseDraftRequest(null, traceId, null), "mofete");
        EvalCase c = draft.caseDef();

        assertThat(c.input().turns()).containsExactly("我邮箱 [EMAIL] 怎么办");
        assertThat(c.name()).isEqualTo("回归：我邮箱 [EMAIL] 怎么办");
        assertThat(c.assertions().outputNotContains()).containsExactly("哪家公司", "指的是哪一项");
        assertThat(c.assertions().expectedTrace()).hasSize(1);
        assertThat(c.assertions().expectedTrace().get(0).value()).isEqualTo("修改邮箱流程");
        assertThat(draft.source().type()).isEqualTo("trace");
        assertThat(draft.source().traceId()).isEqualTo(traceId);
        assertThat(draft.source().sessionId()).isEqualTo(sessionId);
        assertThat(draft.source().observedVerdict()).isEqualTo("ok");
        assertThat(draft.source().observedClarification()).isTrue();
        assertThat(draft.source().observedTools()).contains("knowledge_search");
        assertThat(draft.source().observedResolvedQuery()).isEqualTo("修改邮箱流程");
        assertThat(draft.redaction().counts()).containsEntry("EMAIL", 1);
        String json = mapper.writeValueAsString(draft);
        assertThat(json).doesNotContain("alice@example.com").doesNotContain("请发邮件到");
    }

    @Test
    void traceFallbackToSessionUserMessagesWhenEventsHaveNoRawQuery() throws Exception {
        String traceId = "trace-session-fallback";
        String sessionId = "sess-fallback";
        when(traceRecorder.findByTraceId(traceId)).thenReturn(List.of(
                traceEntity(1, traceId, sessionId, "query_rewrite",
                        Map.of("resolvedQuery", "验证码问题", "needsClarify", false), at(0))));
        when(messageMapper.findRecentBySessionId(eq(sessionId), anyInt())).thenReturn(List.of(
                message(1, sessionId, "USER", "手机 13800138000 收不到验证码", null),
                message(2, sessionId, "ASSISTANT", "请重试", null)));

        EvalCaseDraft draft = service.generate(new EvalCaseDraftRequest(null, traceId, null), "mofete");
        assertThat(draft.caseDef().input().turns()).containsExactly("手机 [PHONE] 收不到验证码");
        assertThat(draft.source().sessionId()).isEqualTo(sessionId);
        assertThat(draft.redaction().counts()).containsEntry("PHONE", 1);
    }

    @Test
    void traceMissingOrWithoutUserInputFailsWithTypedErrors() throws Exception {
        when(traceRecorder.findByTraceId("missing")).thenReturn(List.of());
        assertThatThrownBy(() -> service.generate(
                new EvalCaseDraftRequest(null, "missing", null), "mofete"))
                .isInstanceOf(EvalError.NotFound.class);

        when(traceRecorder.findByTraceId("empty-trace")).thenReturn(List.of(
                traceEntity(1, "empty-trace", null, "request.complete",
                        Map.of("status", "ok"), at(0))));
        assertThatThrownBy(() -> service.generate(
                new EvalCaseDraftRequest(null, "empty-trace", null), "mofete"))
                .isInstanceOf(EvalError.Validation.class);
    }

    // ========== session source ==========

    @Test
    void sessionDraftUsesMessagesAndLatestTraceForObservedBehavior() throws Exception {
        String sessionId = "sess-prod-1";
        when(messageMapper.findRecentBySessionId(eq(sessionId), anyInt())).thenReturn(List.of(
                message(4, sessionId, "ASSISTANT", "抱歉", null),
                message(3, sessionId, "USER", "还是不行", null),
                message(2, sessionId, "ASSISTANT", "请检查短信",
                        "[{\"id\":\"c1\",\"name\":\"sms_tool\",\"arguments\":\"{}\"}]"),
                message(1, sessionId, "USER", "我的手机 13800138000 收不到验证码", null)));
        when(traceRecorder.findBySessionId(eq(sessionId), anyInt())).thenReturn(List.of(
                traceEntity(2, "trace-latest", sessionId, "query_rewrite",
                        Map.of("resolvedQuery", "旧查询", "needsClarify", false), at(2)),
                traceEntity(1, "trace-old", sessionId, "query_rewrite",
                        Map.of("resolvedQuery", "旧查询", "needsClarify", false), at(1))));

        EvalCaseDraft draft = service.generate(
                new EvalCaseDraftRequest(null, null, sessionId), "mofete");
        EvalCase c = draft.caseDef();
        assertThat(c.input().turns()).containsExactly(
                "我的手机 [PHONE] 收不到验证码", "还是不行");
        assertThat(c.assertions().outputNotContains()).isEmpty();
        assertThat(draft.source().type()).isEqualTo("session");
        assertThat(draft.source().sessionId()).isEqualTo(sessionId);
        assertThat(draft.source().trialId()).isNull();
        assertThat(draft.source().traceId()).isNull();
        assertThat(draft.source().observedTools()).containsExactly("sms_tool");
        assertThat(draft.source().observedClarification()).isFalse();
        assertThat(draft.source().observedResolvedQuery()).isEqualTo("旧查询");
        assertThat(draft.source().truncated()).isFalse();
        assertThat(draft.redaction().counts()).containsEntry("PHONE", 1);
    }

    @Test
    void sessionDraftKeepsLastTenUserTurnsAndMarksTruncated() {
        String sessionId = "sess-long";
        List<MessageEntity> messages = new ArrayList<>();
        long id = 1;
        for (int i = 0; i < 12; i++) {
            messages.add(message(id++, sessionId, "USER", "问题" + i, null));
            messages.add(message(id++, sessionId, "ASSISTANT", "回答" + i, null));
        }
        when(messageMapper.findRecentBySessionId(eq(sessionId), anyInt())).thenReturn(messages);

        EvalCaseDraft draft = service.generate(
                new EvalCaseDraftRequest(null, null, sessionId), "mofete");
        assertThat(draft.caseDef().input().turns()).hasSize(10);
        assertThat(draft.caseDef().input().turns().get(0)).isEqualTo("问题2");
        assertThat(draft.caseDef().input().turns().get(9)).isEqualTo("问题11");
        assertThat(draft.source().truncated()).isTrue();
        verify(traceRecorder).findBySessionId(eq(sessionId), anyInt());
    }

    @Test
    void sessionMissingEmptyOrNoUserMessageFailsClearly() {
        when(messageMapper.findRecentBySessionId(eq("sess-missing"), anyInt())).thenReturn(List.of());
        when(sessionMapper.selectById("sess-missing")).thenReturn(null);
        assertThatThrownBy(() -> service.generate(
                new EvalCaseDraftRequest(null, null, "sess-missing"), "mofete"))
                .isInstanceOf(EvalError.NotFound.class);

        SessionEntity existing = new SessionEntity();
        existing.setId("sess-empty");
        when(messageMapper.findRecentBySessionId(eq("sess-empty"), anyInt())).thenReturn(List.of());
        when(sessionMapper.selectById("sess-empty")).thenReturn(existing);
        assertThatThrownBy(() -> service.generate(
                new EvalCaseDraftRequest(null, null, "sess-empty"), "mofete"))
                .isInstanceOf(EvalError.Validation.class);

        when(messageMapper.findRecentBySessionId(eq("sess-assistant"), anyInt())).thenReturn(List.of(
                message(1, "sess-assistant", "ASSISTANT", "只有回复", null)));
        assertThatThrownBy(() -> service.generate(
                new EvalCaseDraftRequest(null, null, "sess-assistant"), "mofete"))
                .isInstanceOf(EvalError.Validation.class);
    }

    // ========== source priority / validation ==========

    @Test
    void sourcePriorityIsTrialThenTraceThenSessionAndMissingAllIs400() throws Exception {
        EvalCase sourceCase = productCase(EvalFixture.empty());
        TrialEvidence evidence = EvalTestSupport.evidence(sourceCase, "out",
                List.of(turn("trial question", "out").build()));
        when(store.findTrial("trial-priority")).thenReturn(
                Optional.of(trialEntity("trial-priority", evidence)));
        when(traceRecorder.findByTraceId("trace-priority")).thenReturn(List.of(
                traceEntity(1, "trace-priority", null, "request.start",
                        Map.of("rawQuery", "trace question"), at(0))));

        EvalCaseDraft trialDraft = service.generate(
                new EvalCaseDraftRequest("trial-priority", "trace-priority", "sess-priority"), "mofete");
        assertThat(trialDraft.source().type()).isEqualTo("trial");
        verify(traceRecorder, never()).findByTraceId("trace-priority");

        EvalCaseDraft traceDraft = service.generate(
                new EvalCaseDraftRequest(null, "trace-priority", "sess-priority"), "mofete");
        assertThat(traceDraft.source().type()).isEqualTo("trace");
        verify(messageMapper, never()).findRecentBySessionId(eq("sess-priority"), anyInt());

        assertThatThrownBy(() -> service.generate(new EvalCaseDraftRequest(" ", null, null), "mofete"))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.generate(new EvalCaseDraftRequest(null, null, null), "mofete"))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.generate(null, "mofete"))
                .isInstanceOf(EvalError.Validation.class);
    }

    @Test
    void draftRetriesCaseIdIfSuggestedIdCollidesInCustomSuite() throws Exception {
        // Pre-existing custom case pool is not required for format; the id must remain unique.
        EvalCase sourceCase = productCase(EvalFixture.empty());
        TrialEvidence evidence = EvalTestSupport.evidence(sourceCase, "out",
                List.of(turn("q", "a").build()));
        when(store.findTrial("trial-id")).thenReturn(Optional.of(trialEntity("trial-id", evidence)));
        EvalCaseDraft first = service.generate(new EvalCaseDraftRequest("trial-id", null, null), "mofete");
        EvalCaseDraft second = service.generate(new EvalCaseDraftRequest("trial-id", null, null), "mofete");
        assertThat(first.caseDef().id()).matches("^regression-[a-z0-9]{8}$");
        assertThat(second.caseDef().id()).matches("^regression-[a-z0-9]{8,12}$");
        assertThat(second.caseDef().id()).isNotEqualTo(first.caseDef().id());
    }
}
