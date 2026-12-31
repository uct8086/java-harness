package uct8086.ai.memory.merge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.core.env.Environment;
import org.springframework.mock.env.MockEnvironment;
import uct8086.ai.common.model.TokenUsage;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.cost.CostTracker;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.support.MemorySanitizer;

class MemoryMergeAdvisorTest {

    private ChatModel chatModel;
    private HarnessProperties properties;
    private ObjectMapper objectMapper;
    private MemorySanitizer sanitizer;
    private CostTracker costTracker;
    private Environment environment;
    private MemoryMergeAdvisor advisor;

    @BeforeEach
    void setUp() {
        chatModel = mock(ChatModel.class);
        properties = new HarnessProperties();
        objectMapper = JsonMapper.builder().findAndAddModules().build();
        sanitizer = new MemorySanitizer();
        costTracker = mock(CostTracker.class);
        environment = new MockEnvironment()
                .withProperty("spring.ai.openai.chat.options.model", "deepseek-v4-pro");
        advisor = new MemoryMergeAdvisor(chatModel, properties, objectMapper, sanitizer,
                costTracker, environment);
    }

    @AfterEach
    void tearDown() {
        advisor.shutdown();
    }

    private MemoryEntry candidate(String id, String content) {
        Instant now = Instant.now();
        return new MemoryEntry(id, "preference", content, now.minusSeconds(600), now.minusSeconds(120),
                "user", "7", "preference", "active", "user_stated", null, 3, false, null, null,
                sanitizer.hash(content), 0, null, now.minusSeconds(600), null, null);
    }

    private MemoryEntry incoming(String content) {
        Instant now = Instant.now();
        return new MemoryEntry(java.util.UUID.randomUUID().toString(), "preference", content,
                now, now, "user", "7", "preference", "active", "user_stated", "s2",
                3, false, null, null, sanitizer.hash(content), 0, null, now, null, null);
    }

    private ChatResponse response(String text) {
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .usage(new DefaultUsage(100, 50, 150))
                .build();
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))), metadata);
    }

    @Test
    void decideParsesUpdateDecisionIncludesCandidatesInPromptAndRecordsUsage() {
        when(chatModel.call(any(Prompt.class))).thenReturn(response("""
                {"action":"UPDATE","targetId":"m1","mergedContent":"用户偏好中文并简洁回答",
                 "category":"preference","kind":"preference","importance":4,"reason":"合并"}
                """));
        MemoryEntry candidate = candidate("m1", "用户偏好中文回答");
        MemoryEntry incoming = incoming("用户偏好简洁回答");

        Optional<MergeDecision> decision = advisor.decide(List.of(candidate), incoming);

        assertThat(decision).isPresent();
        assertThat(decision.get().action()).isEqualTo("UPDATE");
        assertThat(decision.get().targetId()).isEqualTo("m1");
        assertThat(decision.get().mergedContent()).isEqualTo("用户偏好中文并简洁回答");
        assertThat(decision.get().kind()).isEqualTo("preference");
        assertThat(decision.get().importance()).isEqualTo(4);

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        String prompt = promptCaptor.getValue().getUserMessage().getText();
        assertThat(prompt).contains("m1", "用户偏好中文回答", "用户偏好简洁回答",
                "targetId", "mergedContent", "ADD");
        assertThat(promptCaptor.getValue().getOptions()).isInstanceOf(OpenAiChatOptions.class);
        OpenAiChatOptions options = (OpenAiChatOptions) promptCaptor.getValue().getOptions();
        assertThat(options.getModel()).isEqualTo("deepseek-flash");
        assertThat(options.getModel()).isNotEqualTo("gpt-5-mini");
        assertThat(options.getTemperature()).isEqualTo(0.0);
        assertThat(options.getMaxTokens()).isEqualTo(MemoryMergeAdvisor.MAX_TOKENS);
        ArgumentCaptor<TokenUsage> usageCaptor = ArgumentCaptor.forClass(TokenUsage.class);
        verify(costTracker).record(eq(7L), eq("memory-merge"), usageCaptor.capture());
        assertThat(usageCaptor.getValue().totalTokens()).isEqualTo(150);
    }

    @Test
    void decideTimeoutAndExceptionsReturnEmpty() {
        properties.getMemory().setSemanticDedupeLlmTimeoutMs(60);
        when(chatModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            Thread.sleep(500);
            return response("{\"action\":\"ADD\"}");
        });
        MemoryEntry candidate = candidate("m1", "用户偏好中文回答");
        assertThat(advisor.decide(List.of(candidate), incoming("用户偏好简洁回答"))).isEmpty();

        when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("llm down"));
        assertThat(advisor.decide(List.of(candidate), incoming("用户偏好简洁回答"))).isEmpty();
    }

    @Test
    void disabledOrEmptyCandidatesSkipCall() {
        properties.getMemory().setSemanticDedupeLlmEnabled(false);
        MemoryEntry candidate = candidate("m1", "用户偏好中文回答");
        assertThat(advisor.decide(List.of(candidate), incoming("用户偏好简洁回答"))).isEmpty();
        verify(chatModel, never()).call(any(Prompt.class));

        properties.getMemory().setSemanticDedupeLlmEnabled(true);
        assertThat(advisor.decide(List.of(), incoming("用户偏好简洁回答"))).isEmpty();
        assertThat(advisor.decide(List.of(candidate("s1", "password=supersecret")),
                incoming("用户偏好简洁回答"))).isEmpty();
        verify(chatModel, never()).call(any(Prompt.class));
    }

    @Test
    void parseDecisionValidatesActionTargetAndSecretMergedContent() {
        Set<String> ids = Set.of("m1");
        assertThat(advisor.parseDecision("not json", ids)).isEmpty();
        assertThat(advisor.parseDecision("{\"action\":\"DELETE\",\"targetId\":\"m1\"}", ids)).isEmpty();
        assertThat(advisor.parseDecision("{\"action\":\"UPDATE\",\"targetId\":\"ghost\"}", ids)).isEmpty();
        assertThat(advisor.parseDecision(
                "{\"action\":\"MERGE\",\"targetId\":\"m1\",\"mergedContent\":\"password=supersecret\"}", ids))
                .isEmpty();
        assertThat(advisor.parseDecision(
                "```json\n{\"action\":\"ADD\",\"reason\":\"\"}\n```", ids))
                .isPresent()
                .get()
                .extracting(MergeDecision::action)
                .isEqualTo("ADD");
        assertThat(advisor.parseDecision(
                "{\"action\":\"SKIP\",\"targetId\":\"m1\",\"reason\":\"重复\"}", ids))
                .isPresent()
                .get()
                .extracting(MergeDecision::action, MergeDecision::targetId)
                .containsExactly("SKIP", "m1");
    }

    @Test
    void blankSemanticDedupeModelFallsBackToMainModelNotLibraryDefault() {
        properties.getMemory().setSemanticDedupeModel("");
        when(chatModel.call(any(Prompt.class))).thenReturn(response(
                "{\"action\":\"ADD\",\"reason\":\"new\"}"));
        MemoryEntry candidate = candidate("m1", "用户偏好中文回答");

        Optional<MergeDecision> decision = advisor.decide(List.of(candidate), incoming("用户偏好简洁回答"));

        assertThat(decision).isPresent();
        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        OpenAiChatOptions options = (OpenAiChatOptions) promptCaptor.getValue().getOptions();
        assertThat(options.getModel()).isEqualTo("deepseek-v4-pro");
        assertThat(options.getModel()).isNotEqualTo("gpt-5-mini");
    }

    @Test
    void unresolvedModelDegradesWithoutCallingChatModel() {
        properties.getMemory().setSemanticDedupeModel("");
        MemoryMergeAdvisor noModelAdvisor = new MemoryMergeAdvisor(chatModel, properties,
                objectMapper, sanitizer, costTracker, new MockEnvironment());
        try {
            Optional<MergeDecision> decision = noModelAdvisor.decide(
                    List.of(candidate("m1", "用户偏好中文回答")), incoming("用户偏好简洁回答"));

            assertThat(decision).isEmpty();
            verify(chatModel, never()).call(any(Prompt.class));
        } finally {
            noModelAdvisor.shutdown();
        }
    }
}
