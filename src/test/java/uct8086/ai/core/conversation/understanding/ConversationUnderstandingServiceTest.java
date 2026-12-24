package uct8086.ai.core.conversation.understanding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.common.model.ConversationState.PendingClarify;
import uct8086.ai.common.model.ConversationState.SlotValue;
import uct8086.ai.core.config.HarnessProperties;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Behavior tests for {@link ConversationUnderstandingService} with a stubbed LLM
 * understander: fast standalone path, multi-turn subject inheritance, unknown-domain
 * terms, fail-open PASSTHROUGH with retrieval-subject enrichment, low-confidence
 * fallback, genuine clarification guard, empty input and disabled switches.
 */
class ConversationUnderstandingServiceTest {

    private final ObjectMapper mapper = JsonMapper.builder().findAndAddModules().build();
    private HarnessProperties properties;
    private LlmConversationUnderstander understander;
    private UnderstandingValidator validator;
    private ConversationUnderstandingService service;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        understander = mock(LlmConversationUnderstander.class);
        validator = new UnderstandingValidator(properties);
        service = new ConversationUnderstandingService(properties, understander, validator);
    }

    private void stubParsedJson(String json) throws Exception {
        JsonNode root = mapper.readTree(json);
        when(understander.understand(any(UnderstandRequest.class))).thenReturn(
                LlmConversationUnderstander.UnderstandResponse.parsed(root, 12L, "test-model"));
    }

    private void stubFailed(String reason) {
        when(understander.understand(any(UnderstandRequest.class))).thenReturn(
                LlmConversationUnderstander.UnderstandResponse.failed(reason, 20L, "test-model"));
    }

    private static ConversationState stateWithSubject() {
        return new ConversationState(
                ConversationState.CURRENT_SCHEMA_VERSION,
                "leave",
                "query_days",
                Map.of("subject", new SlotValue("星巴克", "user"),
                        "asked", new SlotValue("年假", "user")),
                List.of(),
                null,
                Instant.parse("2026-01-02T03:04:05Z"));
    }

    private static UnderstandRequest request(String raw,
                                             ConversationState previous,
                                             List<AgentMessage> history) {
        return new UnderstandRequest(7L, "s1", raw, previous, history);
    }

    @Test
    void fastStandaloneSkipsLlmWhenNoStateNoHistoryAndNoDependencySignal() {
        properties.getConversation().setFastStandaloneSkip(true);
        UnderstandingResult result = service.understand(
                request("星巴克年假有几天？", ConversationState.empty(), List.of()));

        assertThat(result.source()).isEqualTo(UnderstandingResult.Source.FAST_STANDALONE);
        assertThat(result.resolvedQuery()).isEqualTo("星巴克年假有几天");
        assertThat(result.retrievalQuery()).isEqualTo("星巴克年假有几天");
        assertThat(result.rewritten()).isFalse();
        assertThat(result.degraded()).isFalse();
        assertThat(result.state().slots()).isEmpty();
        verifyNoInteractions(understander);

        UnderstandingResult standaloneWeather = service.understand(
                request("北京天气怎么样？", ConversationState.empty(), List.of()));
        assertThat(standaloneWeather.source()).isEqualTo(UnderstandingResult.Source.FAST_STANDALONE);
        assertThat(standaloneWeather.resolvedQuery()).isEqualTo("北京天气怎么样");
        verifyNoInteractions(understander);
    }

    @Test
    void dependencySignalsPreventFastStandalonePath() {
        assertThat(ConversationUnderstandingService.hasConversationDependency("星巴克年假有几天")).isFalse();
        assertThat(ConversationUnderstandingService.hasConversationDependency("北京天气怎么样")).isFalse();
        assertThat(ConversationUnderstandingService.hasConversationDependency("应该办理什么手续")).isFalse();
        assertThat(ConversationUnderstandingService.hasConversationDependency("它呢")).isTrue();
        assertThat(ConversationUnderstandingService.hasConversationDependency("病假呢")).isTrue();
        assertThat(ConversationUnderstandingService.hasConversationDependency("那个呢")).isTrue();
        assertThat(ConversationUnderstandingService.hasConversationDependency("那东莞有几家医院")).isTrue();
        assertThat(ConversationUnderstandingService.hasConversationDependency("还有哪些医院")).isTrue();
        assertThat(ConversationUnderstandingService.hasConversationDependency("刚才说的怎么申请")).isTrue();
        assertThat(ConversationUnderstandingService.hasConversationDependency("该公司怎么样")).isTrue();
        assertThat(ConversationUnderstandingService.hasConversationDependency("What about it")).isTrue();
    }

    @Test
    void multiTurnFlowExtractsSubjectThenInheritsItAcrossEllipsisAndFollowUp() throws Exception {
        assertThat(properties.getConversation().isFastStandaloneSkip()).isFalse();

        stubParsedJson("""
                {"resolvedQuery":"星巴克年假有几天？","topic":"leave","intent":"query_days",
                 "slots":{"subject":"星巴克","asked":"年假"},"pendingClarify":null,"confidence":0.95}
                """);
        UnderstandingResult first = service.understand(
                request("星巴克年假有几天？", ConversationState.empty(), List.of()));
        assertThat(first.source()).isEqualTo(UnderstandingResult.Source.LLM);
        assertThat(first.resolvedQuery()).contains("星巴克");
        assertThat(first.state().slotValue("subject")).isEqualTo("星巴克");
        assertThat(first.state().slot("subject").source()).isEqualTo("user");
        assertThat(first.state().slotValue("asked")).isEqualTo("年假");
        assertThat(first.retrievalQuery()).isEqualTo("星巴克年假有几天？");
        assertThat(first.degraded()).isFalse();

        // LLM omits subject on the follow-up: the merger must inherit it as inherited.
        stubParsedJson("""
                {"resolvedQuery":"星巴克爱心假有几天？","topic":"leave","intent":"query_days",
                 "slots":{"asked":"爱心假"},"pendingClarify":null,"confidence":0.9}
                """);
        List<AgentMessage> history = List.of(
                AgentMessage.user("星巴克年假有几天？"),
                AgentMessage.assistant("星巴克中国年假是 12.5 天。"));
        UnderstandingResult second = service.understand(
                request("爱心假呢？", first.state(), history));
        assertThat(second.source()).isEqualTo(UnderstandingResult.Source.LLM);
        assertThat(second.resolvedQuery()).contains("星巴克").contains("爱心假")
                .doesNotContain("公司病假");
        assertThat(second.state().slotValue("subject")).isEqualTo("星巴克");
        assertThat(second.state().slot("subject").source()).isEqualTo("inherited");
        assertThat(second.state().slotValue("asked")).isEqualTo("爱心假");
        assertThat(second.state().slot("asked").source()).isEqualTo("user");
        assertThat(second.retrievalQuery()).contains("星巴克");
        assertThat(second.retrievalQuery()).isEqualTo(second.resolvedQuery());

        stubParsedJson("""
                {"resolvedQuery":"星巴克爱心假怎么申请？","topic":"leave","intent":"apply_flow",
                 "slots":{"asked":"爱心假"},"pendingClarify":null,"confidence":0.88}
                """);
        UnderstandingResult third = service.understand(
                request("怎么申请？", second.state(), history));
        assertThat(third.resolvedQuery()).contains("星巴克").contains("爱心假").contains("申请");
        assertThat(third.state().slotValue("subject")).isEqualTo("星巴克");
        assertThat(third.state().slot("subject").source()).isEqualTo("inherited");
        assertThat(third.state().intent()).isEqualTo("apply_flow");
    }

    @Test
    void firstTurnLlmCapturesSubjectThenTimeoutPassthroughPreservesItAndEnrichesRetrieval()
            throws Exception {
        stubParsedJson("""
                {"resolvedQuery":"星巴克年假有几天？","topic":"leave","intent":"query_days",
                 "slots":{"subject":"星巴克","asked":"年假"},"pendingClarify":null,"confidence":0.95}
                """);
        UnderstandingResult first = service.understand(
                request("星巴克年假有几天？", ConversationState.empty(), List.of()));
        assertThat(first.source()).isEqualTo(UnderstandingResult.Source.LLM);
        assertThat(first.state().slotValue("subject")).isEqualTo("星巴克");

        stubFailed("llm_timeout");
        List<AgentMessage> history = List.of(
                AgentMessage.user("星巴克年假有几天？"),
                AgentMessage.assistant("星巴克中国年假是 12.5 天。"));
        UnderstandingResult second = service.understand(
                request("怎么申请？", first.state(), history));

        assertThat(second.source()).isEqualTo(UnderstandingResult.Source.PASSTHROUGH);
        assertThat(second.errorReason()).isEqualTo("llm_timeout");
        assertThat(second.resolvedQuery()).isEqualTo("怎么申请");
        assertThat(second.state().slotValue("subject")).isEqualTo("星巴克");
        assertThat(second.state().slotValue("asked")).isEqualTo("年假");
        assertThat(second.retrievalQuery()).isEqualTo("星巴克 怎么申请");
        assertThat(second.diagnostics()).containsEntry("retrievalFallback", "subject");
        assertThat(second.needsClarification()).isFalse();
    }

    @Test
    void passthroughWithoutSubjectUsesLatestUserHistoryAsRetrievalContext() {
        stubFailed("llm_timeout");
        List<AgentMessage> history = List.of(
                AgentMessage.user("星巴克年假有几天？"),
                AgentMessage.assistant("星巴克中国年假是 12.5 天。"));

        UnderstandingResult result = service.understand(
                request("怎么申请？", ConversationState.empty(), history));

        assertThat(result.source()).isEqualTo(UnderstandingResult.Source.PASSTHROUGH);
        assertThat(result.resolvedQuery()).isEqualTo("怎么申请");
        assertThat(result.retrievalQuery()).isEqualTo("星巴克年假有几天？ 怎么申请");
        assertThat(result.diagnostics()).containsEntry("retrievalFallback", "history");
        assertThat(result.state().slotValue("subject")).isNull();
    }

    @Test
    void unknownDomainTermsAreKeptWithoutAnyVocabulary() throws Exception {
        stubParsedJson("""
                {"resolvedQuery":"星巴克报销标准是什么？","topic":"reimbursement",
                 "intent":"query_standard","slots":{"subject":"星巴克","asked":"报销标准",
                 "leave_type":"星际假"},"pendingClarify":null,"confidence":0.9}
                """);

        UnderstandingResult result = service.understand(
                request("报销标准呢？", stateWithSubject(), List.of(AgentMessage.user("星巴克年假有几天？"))));

        assertThat(result.source()).isEqualTo(UnderstandingResult.Source.LLM);
        assertThat(result.resolvedQuery()).contains("报销标准");
        assertThat(result.state().slotValue("asked")).isEqualTo("报销标准");
        assertThat(result.state().slotValue("leave_type")).isEqualTo("星际假");
        assertThat(result.state().slotValue("subject")).isEqualTo("星巴克");
    }

    @Test
    void llmFailurePassesThroughKeepingPreviousSubjectAndNeverClarifying() {
        ConversationState previous = stateWithSubject();
        List<AgentMessage> history = List.of(AgentMessage.user("星巴克年假有几天？"));

        for (String reason : List.of("llm_timeout", "llm_error", "invalid_json")) {
            stubFailed(reason);

            UnderstandingResult result = service.understand(
                    request("爱心假呢？", previous, history));

            assertThat(result.source()).isEqualTo(UnderstandingResult.Source.PASSTHROUGH);
            assertThat(result.resolvedQuery()).isEqualTo("爱心假呢");
            assertThat(result.retrievalQuery()).isEqualTo("星巴克 爱心假呢");
            assertThat(result.state().topic()).isEqualTo("leave");
            assertThat(result.state().intent()).isEqualTo("query_days");
            assertThat(result.state().slotValue("subject")).isEqualTo("星巴克");
            assertThat(result.state().slotValue("asked")).isEqualTo("年假");
            assertThat(result.state().pendingClarify()).isNull();
            assertThat(result.needsClarification()).isFalse();
            assertThat(result.degraded()).isTrue();
            assertThat(result.errorReason()).isEqualTo(reason);
        }
    }

    @Test
    void lowConfidencePassesThroughWithoutApplyingPatchOrClarifying() throws Exception {
        ConversationState previous = new ConversationState(
                ConversationState.CURRENT_SCHEMA_VERSION,
                "leave",
                "query_days",
                Map.of("subject", new SlotValue("星巴克", "user"),
                        "asked", new SlotValue("年假", "user")),
                List.of(),
                new PendingClarify("旧澄清问题", "old_reason", Instant.parse("2026-01-01T00:00:00Z")),
                Instant.parse("2026-01-02T03:04:05Z"));
        stubParsedJson("""
                {"resolvedQuery":"其他公司爱心假有几天？","topic":"other","intent":"changed",
                 "slots":{"subject":"其他公司","asked":"爱心假"},
                 "pendingClarify":{"question":"你指的是什么？","reason":"missing_reference"},
                 "confidence":0.2}
                """);

        UnderstandingResult result = service.understand(
                request("爱心假呢？", previous, List.of(AgentMessage.user("星巴克年假有几天？"))));

        assertThat(result.source()).isEqualTo(UnderstandingResult.Source.PASSTHROUGH);
        assertThat(result.resolvedQuery()).isEqualTo("爱心假呢");
        assertThat(result.retrievalQuery()).isEqualTo("星巴克 爱心假呢");
        assertThat(result.state().topic()).isEqualTo("leave");
        assertThat(result.state().intent()).isEqualTo("query_days");
        assertThat(result.state().slotValue("subject")).isEqualTo("星巴克");
        assertThat(result.state().slotValue("asked")).isEqualTo("年假");
        assertThat(result.state().pendingClarify()).isNull();
        assertThat(result.needsClarification()).isFalse();
        assertThat(result.degraded()).isTrue();
        assertThat(result.errorReason()).isEqualTo("low_confidence");
        assertThat(result.confidence()).isEqualTo(0.2);
    }

    @Test
    void validatorRejectionPassesThroughWithoutThrowing() throws Exception {
        JsonNode invalidRoot = mapper.readTree("{\"topic\":\"leave\",\"confidence\":0.9}");
        when(understander.understand(any(UnderstandRequest.class))).thenReturn(
                LlmConversationUnderstander.UnderstandResponse.parsed(invalidRoot, 8L, "test-model"));

        UnderstandingResult result = service.understand(
                request("爱心假呢？", stateWithSubject(), List.of()));

        assertThat(result.source()).isEqualTo(UnderstandingResult.Source.PASSTHROUGH);
        assertThat(result.resolvedQuery()).isEqualTo("爱心假呢");
        assertThat(result.retrievalQuery()).isEqualTo("星巴克 爱心假呢");
        assertThat(result.degraded()).isTrue();
        assertThat(result.errorReason()).isEqualTo("missing_resolved_query");
        assertThat(result.state().pendingClarify()).isNull();
        assertThat(result.state().slotValue("subject")).isEqualTo("星巴克");
    }

    @Test
    void highConfidencePendingClarifyIsHonoredOnlyForContextFreeReferenceOnlyInput() throws Exception {
        stubParsedJson("""
                {"resolvedQuery":"它呢？","topic":null,"intent":null,"slots":{},
                 "pendingClarify":{"question":"你指的是什么？","reason":"missing_reference"},
                 "confidence":0.9}
                """);
        UnderstandingResult ambiguous = service.understand(
                request("它呢？", ConversationState.empty(), List.of()));
        assertThat(ambiguous.source()).isEqualTo(UnderstandingResult.Source.LLM);
        assertThat(ambiguous.needsClarification()).isTrue();
        assertThat(ambiguous.state().pendingClarify().question()).isEqualTo("你指的是什么？");
        assertThat(ambiguous.state().pendingClarify().reason()).isEqualTo("missing_reference");

        // With existing context, the same clarification proposal is cleared.
        stubParsedJson("""
                {"resolvedQuery":"星巴克年假呢？","topic":"leave","intent":"query_days",
                 "slots":{"subject":"星巴克"},"pendingClarify":{"question":"你指的是什么？"},
                 "confidence":0.9}
                """);
        UnderstandingResult withContext = service.understand(
                request("它呢？", stateWithSubject(), List.of(AgentMessage.user("星巴克年假有几天？"))));
        assertThat(withContext.source()).isEqualTo(UnderstandingResult.Source.LLM);
        assertThat(withContext.needsClarification()).isFalse();
        assertThat(withContext.state().pendingClarify()).isNull();
        assertThat(withContext.resolvedQuery()).contains("星巴克");

        // Non-reference-only input without context is also not clarified.
        stubParsedJson("""
                {"resolvedQuery":"它在哪里？","pendingClarify":{"question":"你指的是什么？"},
                 "confidence":0.9}
                """);
        UnderstandingResult notReferenceOnly = service.understand(
                request("它在哪里？", ConversationState.empty(), List.of()));
        assertThat(notReferenceOnly.needsClarification()).isFalse();
        assertThat(notReferenceOnly.state().pendingClarify()).isNull();

        // pending-clarify disabled clears even genuine reference-only clarification.
        properties.getConversation().setPendingClarifyEnabled(false);
        stubParsedJson("""
                {"resolvedQuery":"它呢？","pendingClarify":{"question":"你指的是什么？"},
                 "confidence":0.9}
                """);
        UnderstandingResult disabled = service.understand(
                request("它呢？", ConversationState.empty(), List.of()));
        assertThat(disabled.needsClarification()).isFalse();
        assertThat(disabled.state().pendingClarify()).isNull();
    }

    @Test
    void emptyOrPunctuationOnlyQueryReturnsGenericClarificationWithoutCallingLlm() {
        UnderstandingResult result = service.understand(
                request("？？？", stateWithSubject(), List.of()));

        assertThat(result.source()).isEqualTo(UnderstandingResult.Source.PASSTHROUGH);
        assertThat(result.resolvedQuery()).isEmpty();
        assertThat(result.needsClarification()).isTrue();
        assertThat(result.state().pendingClarify().question())
                .isEqualTo(ConversationUnderstandingService.GENERIC_EMPTY_QUERY_QUESTION);
        assertThat(result.state().pendingClarify().reason())
                .isEqualTo(ConversationUnderstandingService.EMPTY_QUERY_REASON);
        verifyNoInteractions(understander);

        properties.getConversation().setPendingClarifyEnabled(false);
        UnderstandingResult disabled = service.understand(
                request("   ", stateWithSubject(), List.of()));
        assertThat(disabled.needsClarification()).isFalse();
        assertThat(disabled.state().slotValue("subject")).isEqualTo("星巴克");
        verifyNoInteractions(understander);
    }

    @Test
    void disabledUnderstandingOrLlmSkipsLlmAndNormalizesOnly() {
        properties.getConversation().setEnabled(false);
        UnderstandingResult disabled = service.understand(
                request("爱心假呢？", stateWithSubject(), List.of(AgentMessage.user("星巴克年假有几天？"))));
        assertThat(disabled.source()).isEqualTo(UnderstandingResult.Source.PASSTHROUGH);
        assertThat(disabled.resolvedQuery()).isEqualTo("爱心假呢");
        assertThat(disabled.retrievalQuery()).isEqualTo("星巴克 爱心假呢");
        assertThat(disabled.errorReason()).isEqualTo("understanding_disabled");
        assertThat(disabled.degraded()).isFalse();
        assertThat(disabled.state().pendingClarify()).isNull();
        verifyNoInteractions(understander);

        properties.getConversation().setEnabled(true);
        properties.getConversation().setLlmEnabled(false);
        UnderstandingResult llmDisabled = service.understand(
                request("爱心假呢？", stateWithSubject(), List.of()));
        assertThat(llmDisabled.source()).isEqualTo(UnderstandingResult.Source.PASSTHROUGH);
        assertThat(llmDisabled.resolvedQuery()).isEqualTo("爱心假呢");
        assertThat(llmDisabled.retrievalQuery()).isEqualTo("星巴克 爱心假呢");
        assertThat(llmDisabled.errorReason()).isEqualTo("llm_disabled");
        verifyNoInteractions(understander);
    }

    @Test
    void retrievalQueryEnrichmentRules() {
        ConversationState state = stateWithSubject();
        assertThat(ConversationUnderstandingService.buildRetrievalQuery("爱心假呢", state, true))
                .isEqualTo("星巴克 爱心假呢");
        assertThat(ConversationUnderstandingService.buildRetrievalQuery("星巴克爱心假呢", state, true))
                .isEqualTo("星巴克爱心假呢");
        assertThat(ConversationUnderstandingService.buildRetrievalQuery("爱心假呢", state, false))
                .isEqualTo("爱心假呢");
        assertThat(ConversationUnderstandingService.buildRetrievalQuery("爱心假呢",
                ConversationState.empty(), true)).isEqualTo("爱心假呢");
        assertThat(ConversationUnderstandingService.buildRetrievalQuery("", state, true)).isEmpty();

        // No subject: latest non-current user history message is prefixed.
        List<AgentMessage> history = List.of(
                AgentMessage.user("星巴克年假有几天？"),
                AgentMessage.assistant("星巴克中国年假是 12.5 天。"),
                AgentMessage.user("   "),
                AgentMessage.user("还有呢"));
        assertThat(ConversationUnderstandingService.buildRetrievalQuery(
                "怎么申请", ConversationState.empty(), true, history))
                .isEqualTo("还有呢 怎么申请");
        assertThat(ConversationUnderstandingService.buildRetrievalQuery(
                "怎么申请", ConversationState.empty(), true,
                List.of(AgentMessage.assistant("只有助手消息"))))
                .isEqualTo("怎么申请");
        assertThat(ConversationUnderstandingService.buildRetrievalQuery(
                "怎么申请", ConversationState.empty(), true,
                List.of(AgentMessage.user("怎么申请？"))))
                .isEqualTo("怎么申请");
        assertThat(ConversationUnderstandingService.buildRetrievalQuery(
                "星巴克年假有几天", ConversationState.empty(), true,
                List.of(AgentMessage.user("星巴克年假有几天？"))))
                .isEqualTo("星巴克年假有几天");
        String longHistory = "星".repeat(200);
        String longRetrieval = ConversationUnderstandingService.buildRetrievalQuery(
                "怎么申请", ConversationState.empty(), true,
                List.of(AgentMessage.user(longHistory)));
        assertThat(longRetrieval).isEqualTo("星".repeat(120) + " 怎么申请");
        assertThat(ConversationUnderstandingService.buildRetrievalQuery(
                "怎么申请", ConversationState.empty(), false,
                List.of(AgentMessage.user("星巴克年假有几天？"))))
                .isEqualTo("怎么申请");
    }

    @Test
    void pendingClarifyFromPreviousStateIsClearedOnNormalTurn() throws Exception {
        ConversationState previous = new ConversationState(
                ConversationState.CURRENT_SCHEMA_VERSION,
                "leave",
                "apply_flow",
                Map.of("subject", new SlotValue("星巴克", "user")),
                List.of(),
                new PendingClarify("上一轮的问题", "missing_context", Instant.parse("2026-01-01T00:00:00Z")),
                Instant.parse("2026-01-02T03:04:05Z"));
        stubParsedJson("""
                {"resolvedQuery":"星巴克年假怎么申请？","topic":"leave","intent":"apply_flow",
                 "slots":{"asked":"年假"},"pendingClarify":null,"confidence":0.9}
                """);

        UnderstandingResult result = service.understand(
                request("怎么申请？", previous, List.of()));

        assertThat(result.state().pendingClarify()).isNull();
        assertThat(result.resolvedQuery()).contains("星巴克").contains("申请");
    }
}
