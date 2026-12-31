package uct8086.ai.skills.retrieval;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.cost.CostTracker;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.support.SkillTestFixtures;

class SkillRerankerTest {

    private ChatModel chatModel;
    private HarnessProperties properties;
    private CostTracker costTracker;
    private SkillReranker reranker;
    private List<Skill> candidates;

    @BeforeEach
    void setUp() {
        chatModel = mock(ChatModel.class);
        properties = new HarnessProperties();
        costTracker = mock(CostTracker.class);
        reranker = new SkillReranker(chatModel, properties, costTracker, new ObjectMapper());
        candidates = List.of(
                SkillTestFixtures.simple("ppt-generator", "当用户要求制作演示文稿时使用", "办公", "演示文稿"),
                SkillTestFixtures.simple("sql-helper", "当用户需要写 SQL 时使用", "研发", "数据库"),
                SkillTestFixtures.simple("weekly-report", "当用户要求写周报时使用", "办公", "文档"));
    }

    private static ChatResponse response(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static ChatResponse responseWithUsage(String text, int promptTokens, int completionTokens) {
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .usage(new DefaultUsage(promptTokens, completionTokens))
                .build();
        return ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage(text))))
                .metadata(metadata)
                .build();
    }

    @Test
    void parsesValidJsonValidatesNamesDeduplicatesAndLimitsTopN() {
        properties.getSkills().setRerankTopN(2);
        when(chatModel.call(any(Prompt.class))).thenReturn(response("""
                {"selected":[
                  {"name":"ppt-generator","reason":"用户要制作演示文稿"},
                  {"name":"not-a-candidate","reason":"非法名称"},
                  {"name":"sql-helper","reason":"写 SQL"},
                  {"name":"ppt-generator","reason":"重复"},
                  {"name":"weekly-report","reason":"超出 topN"}
                ]}"""));

        Optional<SkillReranker.RerankResult> result = reranker.rerank(7L, "制作季度汇报 PPT", candidates);

        assertThat(result).isPresent();
        assertThat(result.get().selected()).extracting(s -> s.skill().name())
                .containsExactly("ppt-generator", "sql-helper");
        assertThat(result.get().selected().get(0).reason()).isEqualTo("用户要制作演示文稿");
        assertThat(result.get().selected().get(1).reason()).isEqualTo("写 SQL");
        verify(costTracker, never()).record(anyLong(), anyString(), any(TokenUsage.class));
    }

    @Test
    void acceptsMarkdownFenceAndPlainArrayForms() {
        when(chatModel.call(any(Prompt.class))).thenReturn(response("""
                ```json
                {"selected":["ppt-generator"]}
                ```"""));
        Optional<SkillReranker.RerankResult> fenced = reranker.rerank(7L, "做个汇报", candidates);
        assertThat(fenced).isPresent();
        assertThat(fenced.get().selected()).extracting(s -> s.skill().name())
                .containsExactly("ppt-generator");

        when(chatModel.call(any(Prompt.class))).thenReturn(response("[\"sql-helper\"]"));
        Optional<SkillReranker.RerankResult> array = reranker.rerank(7L, "写 SQL", candidates);
        assertThat(array).isPresent();
        assertThat(array.get().selected()).extracting(s -> s.skill().name())
                .containsExactly("sql-helper");
    }

    @Test
    void allUnknownNamesReturnEmptyForDegradation() {
        when(chatModel.call(any(Prompt.class))).thenReturn(response(
                "{\"selected\":[{\"name\":\"ghost-skill\",\"reason\":\"x\"}]}"));

        assertThat(reranker.rerank(7L, "任意问题", candidates)).isEmpty();
    }

    @Test
    void malformedOrWrongShapeJsonReturnsEmpty() {
        when(chatModel.call(any(Prompt.class))).thenReturn(response("not a json at all"));
        assertThat(reranker.rerank(7L, "问题", candidates)).isEmpty();

        when(chatModel.call(any(Prompt.class))).thenReturn(response("{\"foo\":\"bar\"}"));
        assertThat(reranker.rerank(7L, "问题", candidates)).isEmpty();

        when(chatModel.call(any(Prompt.class))).thenReturn(response("{\"selected\":[]}"));
        assertThat(reranker.rerank(7L, "问题", candidates)).isEmpty();

        when(chatModel.call(any(Prompt.class))).thenReturn(response("   "));
        assertThat(reranker.rerank(7L, "问题", candidates)).isEmpty();
    }

    @Test
    void chatModelExceptionDegradesWithoutThrowing() {
        when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("llm down"));

        assertThat(reranker.rerank(7L, "问题", candidates)).isEmpty();
    }

    @Test
    void timeoutDegradesToRecallOrder() {
        properties.getSkills().setRerankTimeoutMs(80);
        doAnswer(invocation -> {
            Thread.sleep(2000);
            return response("{\"selected\":[\"ppt-generator\"]}");
        }).when(chatModel).call(any(Prompt.class));

        long start = System.currentTimeMillis();
        Optional<SkillReranker.RerankResult> result = reranker.rerank(7L, "问题", candidates);
        long elapsed = System.currentTimeMillis() - start;

        assertThat(result).isEmpty();
        assertThat(elapsed).isLessThan(1500);
    }

    @Test
    void disabledFlagsSkipLlmCall() {
        properties.getSkills().setRerankEnabled(false);
        assertThat(reranker.rerank(7L, "问题", candidates)).isEmpty();
        verifyNoInteractions(chatModel);

        properties.getSkills().setRerankEnabled(true);
        properties.getSkills().setRerankLlmEnabled(false);
        assertThat(reranker.rerank(7L, "问题", candidates)).isEmpty();
        verifyNoInteractions(chatModel);
    }

    @Test
    void emptyCandidatesSkipLlmCall() {
        assertThat(reranker.rerank(7L, "问题", List.of())).isEmpty();
        verifyNoInteractions(chatModel);
    }

    @Test
    void promptIncludesWhenNotToUseAsExclusionBasis() {
        when(chatModel.call(any(Prompt.class))).thenReturn(response("{\"selected\":[\"ppt-generator\"]}"));
        Skill withNegative = SkillTestFixtures.userSkill(
                "ppt-generator", "制作演示文稿",
                "当用户要求制作演示文稿时使用",
                "用户只是询问数据口径时不要使用",
                "办公", "演示文稿", "FULL_CONTENT");

        reranker.rerank(7L, "做一个季度汇报 PPT", List.of(withNegative));

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(captor.capture());
        String userText = captor.getValue().getUserMessage().getText();
        assertThat(userText)
                .contains("做一个季度汇报 PPT")
                .contains("ppt-generator")
                .contains("whenToUse")
                .contains("whenNotToUse（排除依据）")
                .contains("用户只是询问数据口径时不要使用");
    }

    @Test
    void recordsUsageToCostTrackerUnderPseudoSkillRoutingSession() {
        when(chatModel.call(any(Prompt.class))).thenReturn(responseWithUsage(
                "{\"selected\":[{\"name\":\"ppt-generator\",\"reason\":\"ok\"}]}", 123, 45));

        Optional<SkillReranker.RerankResult> result = reranker.rerank(7L, "制作 PPT", candidates);

        assertThat(result).isPresent();
        ArgumentCaptor<TokenUsage> usageCaptor = ArgumentCaptor.forClass(TokenUsage.class);
        verify(costTracker).record(eq(7L), eq("skill-routing"), usageCaptor.capture());
        assertThat(usageCaptor.getValue().inputTokens()).isEqualTo(123);
        assertThat(usageCaptor.getValue().outputTokens()).isEqualTo(45);
    }

    @Test
    void costTrackerFailureDoesNotBreakRerank() {
        when(chatModel.call(any(Prompt.class))).thenReturn(responseWithUsage(
                "{\"selected\":[\"ppt-generator\"]}", 10, 5));
        org.mockito.Mockito.doThrow(new RuntimeException("db down"))
                .when(costTracker).record(anyLong(), anyString(), any(TokenUsage.class));

        assertThat(reranker.rerank(7L, "制作 PPT", candidates)).isPresent();
    }
}
