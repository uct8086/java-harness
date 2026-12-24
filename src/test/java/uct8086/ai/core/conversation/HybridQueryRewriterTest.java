package uct8086.ai.core.conversation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.common.model.ConversationState.SlotValue;
import uct8086.ai.core.config.HarnessProperties;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Verifies hybrid selection: rule fast path without LLM cost, LLM fallback on
 * standalone/ambiguous rule misses, and safe fallback to the rule result on LLM errors.
 */
class HybridQueryRewriterTest {

    private ChatModel chatModel;
    private HarnessProperties properties;
    private HybridQueryRewriter hybrid;

    @BeforeEach
    void setUp() {
        chatModel = mock(ChatModel.class);
        properties = new HarnessProperties();
        ObjectMapper objectMapper = JsonMapper.builder().findAndAddModules().build();
        RuleBasedRewriter ruleRewriter = new RuleBasedRewriter();
        LlmBasedRewriter llmRewriter = new LlmBasedRewriter(chatModel, properties, objectMapper);
        hybrid = new HybridQueryRewriter(ruleRewriter, llmRewriter, properties);
    }

    private void stubModelResponse(String content) {
        ChatResponse response = new ChatResponse(List.of(new Generation(new AssistantMessage(content))));
        when(chatModel.call(any(Prompt.class))).thenReturn(response);
    }

    private ConversationState leaveState() {
        Map<String, SlotValue> slots = new LinkedHashMap<>();
        slots.put("leave_type", new SlotValue("sick", "user"));
        return new ConversationState(
                ConversationState.CURRENT_SCHEMA_VERSION,
                "leave",
                "query_leave_days",
                slots,
                List.of(),
                null,
                java.time.Instant.parse("2026-01-02T03:04:05Z"));
    }

    @Test
    void explicitRuleHitUsesRuleResultWithoutCallingLlm() {
        QueryRewriteResult result = hybrid.rewrite("公司年假有几天？", ConversationState.empty());

        assertThat(result.resolvedQuery()).isEqualTo("公司年假有几天？");
        assertThat(result.state().intent()).isEqualTo(RuleBasedRewriter.INTENT_QUERY_LEAVE_DAYS);
        assertThat(result.state().slotValue("leave_type")).isEqualTo("annual");
        verifyNoInteractions(chatModel);
    }

    @Test
    void repeatedExplicitQueryWithIdenticalStateStillSkipsLlm() {
        QueryRewriteResult r1 = hybrid.rewrite("公司年假有几天？", ConversationState.empty());
        QueryRewriteResult r2 = hybrid.rewrite("公司年假有几天？", r1.state());

        assertThat(r2.resolvedQuery()).isEqualTo("公司年假有几天？");
        assertThat(r2.state().slotValue("leave_type")).isEqualTo("annual");
        verifyNoInteractions(chatModel);
    }

    @Test
    void pronounRuleHitWithContextDoesNotCallLlm() {
        // Rule resolves "病假呢？" and the pronoun follow-up without any LLM help.
        QueryRewriteResult r1 = hybrid.rewrite("公司年假有几天？", ConversationState.empty());
        QueryRewriteResult r2 = hybrid.rewrite("病假呢？", r1.state());
        QueryRewriteResult r3 = hybrid.rewrite("它怎么申请？", r2.state());

        assertThat(r2.resolvedQuery()).isEqualTo("公司病假有几天？");
        assertThat(r3.resolvedQuery()).isEqualTo("病假怎么申请？");
        verifyNoInteractions(chatModel);
    }

    @Test
    void standaloneRuleMissCallsLlmAndUsesLlmResult() {
        stubModelResponse("""
                {
                  "resolvedQuery": "今天北京天气怎么样？",
                  "topic": "weather",
                  "intent": "query_weather",
                  "slots": {
                    "city": { "value": "北京", "source": "user" }
                  },
                  "pendingClarify": null,
                  "confidence": 0.9,
                  "reason": "补全默认城市"
                }
                """);

        QueryRewriteResult result = hybrid.rewrite(
                "今天天气怎么样？", ConversationState.empty(), List.of(AgentMessage.user("我在北京")));

        assertThat(result.resolvedQuery()).isEqualTo("今天北京天气怎么样？");
        assertThat(result.rewritten()).isTrue();
        assertThat(result.state().topic()).isEqualTo("weather");
        assertThat(result.state().intent()).isEqualTo("query_weather");
        assertThat(result.state().slotValue("city")).isEqualTo("北京");
        verify(chatModel, times(1)).call(any(Prompt.class));
    }

    @Test
    void unresolvedReferencePendingClarifyCallsLlmFallback() {
        stubModelResponse("""
                {
                  "resolvedQuery": "试用期员工病假有几天？",
                  "topic": "leave",
                  "intent": "query_leave_days",
                  "slots": {
                    "leave_type": { "value": "sick", "source": "inherited" },
                    "employment_status": { "value": "probation", "source": "user" }
                  },
                  "pendingClarify": null,
                  "confidence": 0.85,
                  "reason": "结合历史消解省略"
                }
                """);

        QueryRewriteResult result = hybrid.rewrite("那如果我是试用期呢", leaveState(), List.of(
                AgentMessage.user("公司年假有几天？"),
                AgentMessage.assistant("公司年假有 10 天。")));

        assertThat(result.resolvedQuery()).isEqualTo("试用期员工病假有几天？");
        assertThat(result.state().slotValue("employment_status")).isEqualTo("probation");
        assertThat(result.state().pendingClarify()).isNull();
        verify(chatModel, times(1)).call(any(Prompt.class));
    }

    @Test
    void llmFailureFallsBackToRuleResult() {
        when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("network down"));

        QueryRewriteResult result = hybrid.rewrite("那个呢？", ConversationState.empty());

        // Rule result kept: raw query + unresolved_reference clarification.
        assertThat(result.resolvedQuery()).isEqualTo("那个呢？");
        assertThat(result.needsClarification()).isTrue();
        assertThat(result.state().pendingClarify().reason()).isEqualTo("unresolved_reference");
        verify(chatModel, times(1)).call(any(Prompt.class));
    }

    @Test
    void llmInvalidJsonFallsBackToRuleResult() {
        stubModelResponse("not-json-at-all");

        // Recent history counts as conversation context, so the LLM fallback still runs.
        QueryRewriteResult result = hybrid.rewrite("今天天气怎么样？", ConversationState.empty(),
                List.of(AgentMessage.user("我在北京")));

        assertThat(result.resolvedQuery()).isEqualTo("今天天气怎么样？");
        assertThat(result.state().topic()).isNull();
        assertThat(result.state().intent()).isNull();
        assertThat(result.state().pendingClarify()).isNull();
        verify(chatModel, times(1)).call(any(Prompt.class));
    }

    @Test
    void standaloneCompleteQuestionSkipsLlmAndReturnsRawQuery() {
        QueryRewriteResult result = hybrid.rewrite("东莞有几家医院？", ConversationState.empty());

        assertThat(result.resolvedQuery()).isEqualTo("东莞有几家医院？");
        assertThat(result.rewritten()).isFalse();
        assertThat(result.needsClarification()).isFalse();
        assertThat(result.state().topic()).isNull();
        assertThat(result.state().intent()).isNull();
        assertThat(result.state().slots()).isEmpty();
        verifyNoInteractions(chatModel);
    }

    @Test
    void standaloneQueryWithDependencySignalStillCallsLlm() {
        stubModelResponse("""
                {
                  "resolvedQuery": "东莞有几家医院？",
                  "topic": null,
                  "intent": null,
                  "slots": {},
                  "pendingClarify": null,
                  "confidence": 0.9,
                  "reason": "承接上一轮"
                }
                """);

        QueryRewriteResult result = hybrid.rewrite("那东莞有几家医院？", ConversationState.empty());

        assertThat(result.resolvedQuery()).isEqualTo("东莞有几家医院？");
        verify(chatModel, times(1)).call(any(Prompt.class));
    }

    @Test
    void standaloneQueryWithExistingContextStillCallsLlm() {
        stubModelResponse("""
                {
                  "resolvedQuery": "东莞有几家医院？",
                  "topic": "leave",
                  "intent": "query_leave_days",
                  "slots": {
                    "leave_type": { "value": "sick", "source": "user" }
                  },
                  "pendingClarify": null,
                  "confidence": 0.9,
                  "reason": "保留上下文"
                }
                """);

        QueryRewriteResult result = hybrid.rewrite("东莞有几家医院？", leaveState());

        assertThat(result.resolvedQuery()).isEqualTo("东莞有几家医院？");
        verify(chatModel, times(1)).call(any(Prompt.class));
    }

    @Test
    void looksStandaloneDetectsDependencySignals() {
        assertThat(HybridQueryRewriter.looksStandalone("东莞有几家医院？")).isTrue();
        assertThat(HybridQueryRewriter.looksStandalone("公司年假有几天？")).isTrue();
        assertThat(HybridQueryRewriter.looksStandalone("今天天气怎么样？")).isTrue();
        assertThat(HybridQueryRewriter.looksStandalone("应该办理什么手续？")).isTrue();

        assertThat(HybridQueryRewriter.looksStandalone("那个呢？")).isFalse();
        assertThat(HybridQueryRewriter.looksStandalone("病假呢")).isFalse();
        assertThat(HybridQueryRewriter.looksStandalone("它怎么申请？")).isFalse();
        assertThat(HybridQueryRewriter.looksStandalone("刚才说的怎么申请？")).isFalse();
        assertThat(HybridQueryRewriter.looksStandalone("那东莞有几家医院？")).isFalse();
        assertThat(HybridQueryRewriter.looksStandalone("还有哪些医院？")).isFalse();
        assertThat(HybridQueryRewriter.looksStandalone("该公司怎么样？")).isFalse();
        assertThat(HybridQueryRewriter.looksStandalone("上述流程是什么？")).isFalse();
        assertThat(HybridQueryRewriter.looksStandalone("前面提到的那家")).isFalse();
        assertThat(HybridQueryRewriter.looksStandalone("")).isFalse();
    }

    @Test
    void lowConfidenceFromLlmKeepsPreviousStateAndAddsClarifyWithoutFallingBackToRules() {
        ConversationState previous = leaveState();
        stubModelResponse("""
                {
                  "resolvedQuery": "年假有几天？",
                  "topic": "reimbursement",
                  "intent": "apply_flow",
                  "slots": {
                    "leave_type": { "value": "annual", "source": "user" }
                  },
                  "pendingClarify": "你是指试用期员工的病假天数吗？",
                  "confidence": 0.2,
                  "reason": "不确定"
                }
                """);

        QueryRewriteResult result = hybrid.rewrite("那如果我是试用期呢", previous, List.of());

        assertThat(result.resolvedQuery()).isEqualTo("那如果我是试用期呢");
        assertThat(result.state().topic()).isEqualTo("leave");
        assertThat(result.state().intent()).isEqualTo("query_leave_days");
        assertThat(result.state().slots()).isEqualTo(previous.slots());
        assertThat(result.needsClarification()).isTrue();
        assertThat(result.state().pendingClarify().question()).isEqualTo("你是指试用期员工的病假天数吗？");
        verify(chatModel, times(1)).call(any(Prompt.class));
    }

    @Test
    void llmDisabledBehavesExactlyLikePureRuleRewriter() {
        properties.setRewriteLlmEnabled(false);

        QueryRewriteResult standalone = hybrid.rewrite("今天天气怎么样？", ConversationState.empty());
        assertThat(standalone.resolvedQuery()).isEqualTo("今天天气怎么样？");
        assertThat(standalone.state().pendingClarify()).isNull();

        QueryRewriteResult clarify = hybrid.rewrite("那个呢？", ConversationState.empty());
        assertThat(clarify.resolvedQuery()).isEqualTo("那个呢？");
        assertThat(clarify.state().pendingClarify().reason()).isEqualTo("unresolved_reference");

        verifyNoInteractions(chatModel);
    }

    @Test
    void blankQueryDoesNotCallLlm() {
        QueryRewriteResult result = hybrid.rewrite("   ", ConversationState.empty());

        assertThat(result.resolvedQuery()).isEmpty();
        verify(chatModel, never()).call(any(Prompt.class));
    }

    private ConversationState pendingMissingContextState() {
        return new ConversationState(
                ConversationState.CURRENT_SCHEMA_VERSION,
                null,
                RuleBasedRewriter.INTENT_APPLY_FLOW,
                Map.of(),
                List.of(),
                new ConversationState.PendingClarify(
                        "请问你想咨询哪一项的申请流程？例如年假、病假等。",
                        "missing_context",
                        java.time.Instant.parse("2026-01-02T03:04:05Z")),
                java.time.Instant.parse("2026-01-02T03:04:05Z"));
    }

    @Test
    void pendingClarifyAnswerResolvedByRuleSkipsLlm() {
        QueryRewriteResult result = hybrid.rewrite("病假", pendingMissingContextState());

        assertThat(result.resolvedQuery()).isEqualTo("病假怎么申请？");
        assertThat(result.state().slotValue("leave_type")).isEqualTo("sick");
        assertThat(result.state().pendingClarify()).isNull();
        verifyNoInteractions(chatModel);
    }

    @Test
    void pendingClarifyUncertainAnswerFallsBackToLlm() {
        stubModelResponse("""
                {
                  "resolvedQuery": "病假怎么申请？",
                  "topic": "leave",
                  "intent": "apply_flow",
                  "slots": {
                    "leave_type": { "value": "sick", "source": "user" }
                  },
                  "pendingClarify": null,
                  "confidence": 0.92,
                  "reason": "结合 pendingClarify 推断为病假"
                }
                """);

        QueryRewriteResult result = hybrid.rewrite("不知道", pendingMissingContextState());

        assertThat(result.resolvedQuery()).isEqualTo("病假怎么申请？");
        assertThat(result.state().slotValue("leave_type")).isEqualTo("sick");
        assertThat(result.state().pendingClarify()).isNull();
        verify(chatModel, times(1)).call(any(Prompt.class));
    }
}
