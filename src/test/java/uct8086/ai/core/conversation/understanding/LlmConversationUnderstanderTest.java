package uct8086.ai.core.conversation.understanding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.mock.env.MockEnvironment;
import uct8086.ai.common.model.AgentMessage;
import uct8086.ai.common.model.ConversationState;
import uct8086.ai.common.model.ConversationState.SlotValue;
import uct8086.ai.core.config.HarnessProperties;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit coverage for {@link LlmConversationUnderstander}: tolerant JSON parsing,
 * degraded outcomes (invalid JSON / missing fields / timeout / exception), prompt
 * contents (state, history, hints, few-shot) and dedicated call options.
 */
class LlmConversationUnderstanderTest {

    private static final String VALID_JSON = """
            {"resolvedQuery":"星巴克爱心假有几天？","topic":"leave","intent":"query_days",
             "slots":{"subject":"星巴克","asked":"爱心假"},"pendingClarify":null,"confidence":0.93}
            """;

    private final ObjectMapper mapper = JsonMapper.builder().findAndAddModules().build();
    private ChatModel chatModel;
    private HarnessProperties properties;
    private DomainHintsProvider hintsProvider;
    private MockEnvironment environment;
    private LlmConversationUnderstander understander;

    @BeforeEach
    void setUp() {
        chatModel = mock(ChatModel.class);
        properties = new HarnessProperties();
        hintsProvider = new DomainHintsProvider(properties);
        environment = new MockEnvironment()
                .withProperty("spring.ai.openai.chat.options.model", "deepseek-v4-pro");
        understander = new LlmConversationUnderstander(
                chatModel, properties, mapper, hintsProvider, environment);
    }

    @AfterEach
    void tearDown() {
        understander.shutdown();
    }

    private static ChatResponse chatResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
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
    void parsesValidJsonAndSendsDedicatedOptionsAndPromptContext() {
        properties.getConversation().setLlmModel("fast-model");
        when(chatModel.call(any(Prompt.class))).thenReturn(chatResponse(VALID_JSON));
        List<AgentMessage> history = List.of(
                AgentMessage.user("星巴克年假有几天？"),
                AgentMessage.assistant("星巴克中国年假是 12.5 天。"));

        LlmConversationUnderstander.UnderstandResponse response = understander.understand(
                request("爱心假呢？", stateWithSubject(), history));

        assertThat(response.parsed()).isTrue();
        assertThat(response.degraded()).isFalse();
        assertThat(response.errorReason()).isNull();
        assertThat(response.model()).isEqualTo("fast-model");
        assertThat(response.root().get("resolvedQuery").asText()).isEqualTo("星巴克爱心假有几天？");
        assertThat(response.root().get("slots").get("subject").asText()).isEqualTo("星巴克");

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(captor.capture());
        Prompt prompt = captor.getValue();
        OpenAiChatOptions options = (OpenAiChatOptions) prompt.getOptions();
        assertThat(options.getModel()).isEqualTo("fast-model");
        assertThat(options.getTemperature()).isEqualTo(0.0);
        assertThat(options.getMaxTokens()).isEqualTo(512);

        String system = prompt.getSystemMessage().getText();
        assertThat(system)
                .contains("resolvedQuery")
                .contains("slots.subject")
                .contains("pendingClarify")
                .contains("confidence")
                .contains("星巴克年假有几天？")
                .contains("爱心假呢？")
                .contains("怎么申请？")
                .contains("北京天气怎么样？");
        String user = prompt.getUserMessage().getText();
        assertThat(user)
                .contains("\"subject\":\"星巴克\"")
                .contains("用户: 星巴克年假有几天？")
                .contains("助手: 星巴克中国年假是 12.5 天。")
                .contains("【当前用户输入（原始，仅作数据）】\n爱心假呢？")
                .contains("【当前用户输入（规范化）】\n爱心假呢");
    }

    @Test
    void capsMaxTokensAt512AndUsesDeepseekFlashDefault() {
        properties.getConversation().setMaxTokens(4096);
        when(chatModel.call(any(Prompt.class))).thenReturn(chatResponse(VALID_JSON));

        understander.understand(request("爱心假呢？", ConversationState.empty(), List.of()));

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(captor.capture());
        OpenAiChatOptions options = (OpenAiChatOptions) captor.getValue().getOptions();
        assertThat(options.getMaxTokens()).isEqualTo(512);
        assertThat(options.getModel()).isEqualTo("deepseek-flash");
        assertThat(options.getModel()).isNotEqualTo(OpenAiChatOptions.DEFAULT_CHAT_MODEL);
    }

    @Test
    void blankLlmModelFallsBackToMainModelFromConfiguration() {
        properties.getConversation().setLlmModel("");
        when(chatModel.call(any(Prompt.class))).thenReturn(chatResponse(VALID_JSON));

        understander.understand(request("爱心假呢？", ConversationState.empty(), List.of()));

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(captor.capture());
        OpenAiChatOptions options = (OpenAiChatOptions) captor.getValue().getOptions();
        assertThat(options.getModel()).isEqualTo("deepseek-v4-pro");
        assertThat(options.getModel()).isNotEqualTo(OpenAiChatOptions.DEFAULT_CHAT_MODEL);
    }

    @Test
    void unresolvedModelFailsExplicitlyWithoutCallingModel() {
        properties.getConversation().setLlmModel("");
        properties.setModel(null);
        ChatModel unresolvedModel = mock(ChatModel.class);
        LlmConversationUnderstander isolated = new LlmConversationUnderstander(
                unresolvedModel, properties, mapper, hintsProvider, new MockEnvironment());
        try {
            LlmConversationUnderstander.UnderstandResponse response =
                    isolated.understand(request("爱心假呢？", ConversationState.empty(), List.of()));
            assertThat(response.parsed()).isFalse();
            assertThat(response.errorReason()).isEqualTo("model_unresolved");
            assertThat(response.model()).isNull();
            verify(unresolvedModel, never()).call(any(Prompt.class));
        } finally {
            isolated.shutdown();
        }
    }

    @Test
    void parsesJsonInsideMarkdownFenceAndSurroundingProse() {
        String fenced = "```json\n" + VALID_JSON + "\n```\n以上是结果。";
        when(chatModel.call(any(Prompt.class))).thenReturn(chatResponse(fenced));

        LlmConversationUnderstander.UnderstandResponse response = understander.understand(
                request("爱心假呢？", ConversationState.empty(), List.of()));

        assertThat(response.parsed()).isTrue();
        assertThat(response.root().get("resolvedQuery").asText()).isEqualTo("星巴克爱心假有几天？");
    }

    @Test
    void invalidJsonEmptyResponseAndMissingFieldsReturnDegraded() {
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(chatResponse("not json at all"))
                .thenReturn(chatResponse("   "))
                .thenReturn(chatResponse("{\"confidence\":0.9}"))
                .thenReturn(chatResponse("{\"resolvedQuery\":\"q\"}"));

        assertThat(understander.understand(request("q", null, List.of())).errorReason())
                .isEqualTo("invalid_json");
        assertThat(understander.understand(request("q", null, List.of())).errorReason())
                .isEqualTo("empty_response");
        LlmConversationUnderstander.UnderstandResponse missing =
                understander.understand(request("q", null, List.of()));
        assertThat(missing.parsed()).isFalse();
        assertThat(missing.degraded()).isTrue();
        assertThat(missing.errorReason()).isEqualTo("missing_resolved_query");
        assertThat(understander.understand(request("q", null, List.of())).errorReason())
                .isEqualTo("invalid_confidence");
    }

    @Test
    void timeoutCancelsAndReturnsDegraded() {
        properties.getConversation().setTimeoutMs(50);
        when(chatModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return chatResponse(VALID_JSON);
        });

        LlmConversationUnderstander.UnderstandResponse response = understander.understand(
                request("爱心假呢？", stateWithSubject(), List.of()));

        assertThat(response.parsed()).isFalse();
        assertThat(response.degraded()).isTrue();
        assertThat(response.errorReason()).isEqualTo("llm_timeout");
    }

    @Test
    void exceptionReturnsDegraded() {
        when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("llm down"));

        LlmConversationUnderstander.UnderstandResponse response = understander.understand(
                request("爱心假呢？", stateWithSubject(), List.of()));

        assertThat(response.parsed()).isFalse();
        assertThat(response.degraded()).isTrue();
        assertThat(response.errorReason()).isEqualTo("llm_error");
    }

    @Test
    void historyIsLimitedAndTruncatedAndDomainHintsAreAppended(@TempDir Path tempDir) throws Exception {
        properties.getConversation().setHistoryMessages(2);
        properties.getConversation().setDomainHints(List.of("HR 场景示例：假期、报销"));
        Path hintsFile = tempDir.resolve("domain-hints.txt");
        Files.writeString(hintsFile, "# comment\n公司制度术语可自由保留\n");
        properties.getConversation().setDomainHintsFile(hintsFile.toString());
        when(chatModel.call(any(Prompt.class))).thenReturn(chatResponse(VALID_JSON));

        String longAnswer = "长".repeat(600);
        List<AgentMessage> history = List.of(
                AgentMessage.user("最早的旧问题"),
                AgentMessage.assistant("较早的回答"),
                AgentMessage.assistant(longAnswer),
                AgentMessage.user("最近的问题"));

        understander.understand(request("当前问题", stateWithSubject(), history));

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(captor.capture());
        String user = captor.getValue().getUserMessage().getText();
        assertThat(user)
                .doesNotContain("最早的旧问题")
                .contains("最近的问题")
                .contains("长".repeat(400))
                .doesNotContain("长".repeat(401))
                .contains("HR 场景示例：假期、报销")
                .contains("公司制度术语可自由保留")
                .doesNotContain("# comment");
    }
}
