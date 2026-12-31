package uct8086.ai.rag.rerank;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.mock.env.MockEnvironment;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.cost.CostTracker;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import uct8086.ai.rag.model.KnowledgeHit;

class RagRerankerTest {

    private ChatModel chatModel;
    private HarnessProperties properties;
    private CostTracker costTracker;
    private MockEnvironment environment;
    private RagReranker reranker;
    private List<KnowledgeHit> candidates;

    @BeforeEach
    void setUp() {
        chatModel = mock(ChatModel.class);
        properties = new HarnessProperties();
        costTracker = mock(CostTracker.class);
        environment = new MockEnvironment()
                .withProperty("spring.ai.openai.chat.options.model", "deepseek-v4-pro");
        reranker = new RagReranker(chatModel, properties, costTracker, new ObjectMapper(), environment);
        candidates = List.of(
                new KnowledgeHit("c1", "d1", "Title 1", "Sec 1", "content one", null,
                        0.9, "h1", "docs", 0),
                new KnowledgeHit("c2", "d2", "Title 2", "Sec 2", "content two", null,
                        0.8, "h2", "docs", 0));
    }

    private static ChatResponse response(String text, int inputTokens, int outputTokens) {
        return new ChatResponse(
                List.of(new Generation(new AssistantMessage(text))),
                ChatResponseMetadata.builder()
                        .usage(new DefaultUsage(inputTokens, outputTokens))
                        .build());
    }

    @Test
    void rerankSelectsValidChunkIdsAndRecordsCost() {
        when(chatModel.call(any(Prompt.class))).thenReturn(
                response("{\"selected\":[{\"chunkId\":\"c2\",\"reason\":\"best\"},{\"chunkId\":\"bogus\"}]}", 11, 7));

        Optional<List<String>> result = reranker.rerank(7L, "query", candidates);

        assertThat(result).isPresent();
        assertThat(result.get()).containsExactly("c2");
        verify(costTracker).record(eq(7L), eq("rag-rerank"), any(TokenUsage.class));
    }

    @Test
    void rerankRespectsTopNLimit() {
        properties.getRag().setRerankTopN(1);
        when(chatModel.call(any(Prompt.class))).thenReturn(
                response("{\"selected\":[{\"chunkId\":\"c2\"},{\"chunkId\":\"c1\"}]}", 1, 1));

        Optional<List<String>> result = reranker.rerank(7L, "query", candidates);

        assertThat(result).isPresent();
        assertThat(result.get()).containsExactly("c2");
    }

    @Test
    void disabledOrMissingModelReturnsEmptyWithoutCallingModel() {
        properties.getRag().setRerankEnabled(false);
        assertThat(reranker.rerank(7L, "q", candidates)).isEmpty();
        verifyNoInteractions(chatModel);

        properties.getRag().setRerankEnabled(true);
        properties.getRag().setRerankLlmEnabled(false);
        assertThat(reranker.rerank(7L, "q", candidates)).isEmpty();
        verifyNoInteractions(chatModel);

        assertThat(reranker.rerank(7L, "q", List.of())).isEmpty();
    }

    @Test
    void invalidOutputAndCallFailureDegradeToEmpty() {
        when(chatModel.call(any(Prompt.class))).thenReturn(response("not json at all", 0, 0));
        assertThat(reranker.rerank(7L, "q", candidates)).isEmpty();

        when(chatModel.call(any(Prompt.class))).thenReturn(response("{\"selected\":[{\"chunkId\":\"unknown\"}]}", 0, 0));
        assertThat(reranker.rerank(7L, "q", candidates)).isEmpty();

        when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("llm down"));
        assertThat(reranker.rerank(7L, "q", candidates)).isEmpty();
        verify(costTracker, never()).record(any(), any(), any());
    }

    @Test
    void timeoutDegradesToEmpty() {
        properties.getRag().setRerankTimeoutMs(20);
        when(chatModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            Thread.sleep(400);
            return response("{\"selected\":[{\"chunkId\":\"c1\"}]}", 1, 1);
        });

        Optional<List<String>> result = reranker.rerank(7L, "q", candidates);

        assertThat(result).isEmpty();
    }

    @Test
    void parseResponseAcceptsFencedJsonAndStringArrays() {
        assertThat(reranker.parseResponse(
                "```json\n{\"results\":[\"c1\",\"unknown\"]}\n```", candidates))
                .contains(List.of("c1"));
        assertThat(reranker.parseResponse("[\"c2\"]", candidates)).contains(List.of("c2"));
        assertThat(reranker.parseResponse("{\"chunks\":[]}", candidates))
                .isPresent().get().isEqualTo(List.of());
        assertThat(reranker.parseResponse(null, candidates)).isEmpty();
    }

    @Test
    void emptySelectedArrayIsValidEmptyNotDegraded() {
        when(chatModel.call(any(Prompt.class))).thenReturn(
                response("{\"selected\":[]}", 5, 3));

        Optional<List<String>> result = reranker.rerank(7L, "query", candidates);

        assertThat(result).isPresent();
        assertThat(result.get()).isEmpty();
        verify(costTracker).record(eq(7L), eq("rag-rerank"), any(TokenUsage.class));
        // valid empty via other accepted array keys / plain array
        assertThat(reranker.parseResponse("{\"results\":[]}", candidates))
                .isPresent().get().isEqualTo(List.of());
        assertThat(reranker.parseResponse("[]", candidates))
                .isPresent().get().isEqualTo(List.of());
    }

    @Test
    void parseResponseTreatsMalformedOrAllInvalidIdsAsDegraded() {
        assertThat(reranker.parseResponse("{\"foo\":\"bar\"}", candidates)).isEmpty();
        assertThat(reranker.parseResponse("not json", candidates)).isEmpty();
        assertThat(reranker.parseResponse("{\"selected\":[{\"chunkId\":\"unknown\"}]}", candidates))
                .isEmpty();
        assertThat(reranker.parseResponse("{\"selected\":[{},{\"chunkId\":\"bogus\"}]}", candidates))
                .isEmpty();
        // partial valid ids keep the valid ones in order
        assertThat(reranker.parseResponse(
                "{\"selected\":[{\"chunkId\":\"c2\"},{\"chunkId\":\"bogus\"},{\"chunkId\":\"c1\"}]}",
                candidates))
                .contains(List.of("c2", "c1"));
    }

    @Test
    void promptInstructsToPreferPartialRelevanceOverEmptySelection() {
        org.mockito.ArgumentCaptor<Prompt> promptCaptor = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        when(chatModel.call(promptCaptor.capture())).thenReturn(
                response("{\"selected\":[{\"chunkId\":\"c1\"}]}", 1, 1));

        reranker.rerank(7L, "query", candidates);

        String systemText = promptCaptor.getValue().getInstructions().stream()
                .filter(org.springframework.ai.chat.messages.SystemMessage.class::isInstance)
                .map(org.springframework.ai.chat.messages.Message::getText)
                .findFirst()
                .orElse("");
        assertThat(systemText)
                .contains("尽量选出最相关")
                .contains("不要轻易返回空")
                .contains("严格 JSON");
    }

    @Test
    void rerankPromptUsesFastModelOptionsNotLibraryDefault() {
        properties.getRag().setRerankModel("deepseek-flash");
        org.mockito.ArgumentCaptor<Prompt> promptCaptor = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        when(chatModel.call(promptCaptor.capture())).thenReturn(
                response("{\"selected\":[{\"chunkId\":\"c1\"}]}", 1, 1));

        reranker.rerank(7L, "query", candidates);

        OpenAiChatOptions options = (OpenAiChatOptions) promptCaptor.getValue().getOptions();
        assertThat(options).isNotNull();
        assertThat(options.getModel()).isEqualTo("deepseek-flash");
        assertThat(options.getModel()).isNotEqualTo(OpenAiChatOptions.DEFAULT_CHAT_MODEL);
        assertThat(options.getTemperature()).isEqualTo(0.0);
        assertThat(options.getMaxTokens()).isNotNull().isPositive();
    }

    @Test
    void rerankModelOverrideAndMainModelFallback() {
        properties.getRag().setRerankModel("custom-rerank");
        org.mockito.ArgumentCaptor<Prompt> overrideCaptor = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        when(chatModel.call(overrideCaptor.capture())).thenReturn(
                response("{\"selected\":[{\"chunkId\":\"c1\"}]}", 1, 1));
        reranker.rerank(7L, "query", candidates);
        assertThat(((OpenAiChatOptions) overrideCaptor.getValue().getOptions()).getModel())
                .isEqualTo("custom-rerank");

        properties.getRag().setRerankModel("");
        org.mockito.ArgumentCaptor<Prompt> fallbackCaptor = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        when(chatModel.call(fallbackCaptor.capture())).thenReturn(
                response("{\"selected\":[{\"chunkId\":\"c1\"}]}", 1, 1));
        reranker.rerank(7L, "query", candidates);
        assertThat(((OpenAiChatOptions) fallbackCaptor.getValue().getOptions()).getModel())
                .isEqualTo("deepseek-v4-pro");
    }

    @Test
    void unresolvedRerankModelDegradesWithoutCallingModel() {
        properties.getRag().setRerankModel("");
        properties.setModel(null);
        ChatModel unresolvedModel = mock(ChatModel.class);
        when(unresolvedModel.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().build());
        RagReranker isolated = new RagReranker(unresolvedModel, properties, costTracker,
                new ObjectMapper(), new MockEnvironment());
        try {
            assertThat(isolated.rerank(7L, "query", candidates)).isEmpty();
            verify(unresolvedModel, never()).call(any(Prompt.class));
        } finally {
            isolated.shutdown();
        }
    }
}
