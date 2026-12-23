package uct8086.ai.rag;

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

class RagRerankerTest {

    private ChatModel chatModel;
    private HarnessProperties properties;
    private CostTracker costTracker;
    private RagReranker reranker;
    private List<KnowledgeHit> candidates;

    @BeforeEach
    void setUp() {
        chatModel = mock(ChatModel.class);
        properties = new HarnessProperties();
        costTracker = mock(CostTracker.class);
        reranker = new RagReranker(chatModel, properties, costTracker, new ObjectMapper());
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
        assertThat(reranker.parseResponse("{\"chunks\":[]}", candidates)).isEmpty();
        assertThat(reranker.parseResponse(null, candidates)).isEmpty();
    }
}
