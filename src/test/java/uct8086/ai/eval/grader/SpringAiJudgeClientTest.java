package uct8086.ai.eval.grader;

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
import org.springframework.mock.env.MockEnvironment;
import uct8086.ai.core.config.HarnessProperties;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpringAiJudgeClientTest {

    private ChatModel chatModel;
    private HarnessProperties properties;
    private MockEnvironment environment;
    private SpringAiJudgeClient client;

    @BeforeEach
    void setUp() {
        chatModel = mock(ChatModel.class);
        properties = new HarnessProperties();
        environment = new MockEnvironment()
                .withProperty("spring.ai.openai.chat.options.model", "deepseek-v4-pro");
        client = new SpringAiJudgeClient(chatModel, properties, environment);
    }

    private static JudgeClient.JudgeRequest request(String model) {
        return new JudgeClient.JudgeRequest(model, "system", "user", 256, 0.0);
    }

    private static ChatResponse response(String text, String metadataModel) {
        return new ChatResponse(
                List.of(new Generation(new AssistantMessage(text))),
                ChatResponseMetadata.builder()
                        .model(metadataModel)
                        .usage(new DefaultUsage(10, 4))
                        .build());
    }

    private OpenAiChatOptions capturedOptions() {
        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(captor.capture());
        Prompt prompt = captor.getValue();
        assertThat(prompt.getOptions()).isInstanceOf(OpenAiChatOptions.class);
        return (OpenAiChatOptions) prompt.getOptions();
    }

    @Test
    void explicitRequestModelIsSetOnPromptOptions() {
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(response("{\"ok\":true}", "deepseek-flash"));

        JudgeClient.JudgeResponse response = client.complete(request("deepseek-flash"));

        OpenAiChatOptions options = capturedOptions();
        assertThat(options.getModel()).isEqualTo("deepseek-flash");
        assertThat(options.getModel()).isNotEqualTo(OpenAiChatOptions.DEFAULT_CHAT_MODEL);
        assertThat(options.getTemperature()).isEqualTo(0.0);
        assertThat(options.getMaxTokens()).isEqualTo(256);
        assertThat(response.model()).isEqualTo("deepseek-flash");
        assertThat(response.inputTokens()).isEqualTo(10);
        assertThat(response.outputTokens()).isEqualTo(4);
    }

    @Test
    void blankRequestModelUsesChatModelDefaultOptionsInsteadOfGpt5Mini() {
        properties.getEval().setJudgeModel("");
        when(chatModel.getDefaultOptions()).thenReturn(
                OpenAiChatOptions.builder().model("deepseek-v4-pro").build());
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(response("ok", "deepseek-v4-pro"));

        JudgeClient.JudgeResponse response = client.complete(request(null));

        OpenAiChatOptions options = capturedOptions();
        assertThat(options.getModel()).isEqualTo("deepseek-v4-pro");
        assertThat(options.getModel()).isNotEqualTo(OpenAiChatOptions.DEFAULT_CHAT_MODEL);
        assertThat(response.model()).isEqualTo("deepseek-v4-pro");
    }

    @Test
    void blankRequestModelFallsBackToSpringAiConfigWhenChatModelOptionsAreLibraryDefault() {
        properties.getEval().setJudgeModel("");
        when(chatModel.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().build());
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(response("ok", "deepseek-v4-pro"));

        client.complete(request(""));

        OpenAiChatOptions options = capturedOptions();
        assertThat(options.getModel()).isEqualTo("deepseek-v4-pro");
        assertThat(options.getModel()).isNotEqualTo(OpenAiChatOptions.DEFAULT_CHAT_MODEL);
    }

    @Test
    void unresolvedModelFailsExplicitlyWithoutCallingModel() {
        properties.setModel(null);
        MockEnvironment emptyEnvironment = new MockEnvironment();
        when(chatModel.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().build());
        SpringAiJudgeClient isolated = new SpringAiJudgeClient(chatModel, properties, emptyEnvironment);

        assertThatThrownBy(() -> isolated.complete(request(null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no judge model resolved");
        verify(chatModel, never()).call(any(Prompt.class));
    }

    @Test
    void responseMetadataModelIsPreferredWhenPresent() {
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(response("ok", "deepseek-v4-pro-2026"));

        JudgeClient.JudgeResponse response = client.complete(request("deepseek-flash"));

        assertThat(response.model()).isEqualTo("deepseek-v4-pro-2026");
        assertThat(capturedOptions().getModel()).isEqualTo("deepseek-flash");
    }
}
