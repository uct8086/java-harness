package uct8086.ai.core.config;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ModelOptionResolverTest {

    @Test
    void priorityOrderRequestedMainOverrideChatModelDefaultSpringProperty() {
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.getDefaultOptions()).thenReturn(
                OpenAiChatOptions.builder().model("model-from-chat-model").build());
        MockEnvironment env = new MockEnvironment()
                .withProperty("spring.ai.openai.chat.options.model", "model-from-spring");

        assertThat(ModelOptionResolver.resolveModel(
                "requested-model", chatModel, env, "explicit-main"))
                .isEqualTo("requested-model");
        assertThat(ModelOptionResolver.resolveModel(
                " ", chatModel, env, "explicit-main"))
                .isEqualTo("explicit-main");
        assertThat(ModelOptionResolver.resolveModel(
                null, chatModel, env, null))
                .isEqualTo("model-from-chat-model");
    }

    @Test
    void libraryDefaultIsRejectedUnlessExplicitlyConfigured() {
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().build());
        MockEnvironment env = new MockEnvironment()
                .withProperty("spring.ai.openai.chat.options.model", "deepseek-v4-pro");

        assertThat(OpenAiChatOptions.builder().build().getModel())
                .isEqualTo(OpenAiChatOptions.DEFAULT_CHAT_MODEL);
        assertThat(ModelOptionResolver.resolveModel(null, chatModel, env, null))
                .isEqualTo("deepseek-v4-pro");

        MockEnvironment empty = new MockEnvironment();
        assertThat(ModelOptionResolver.resolveModel(null, chatModel, empty, null)).isNull();

        MockEnvironment explicitDefault = new MockEnvironment()
                .withProperty("spring.ai.openai.chat.options.model",
                        OpenAiChatOptions.DEFAULT_CHAT_MODEL);
        assertThat(ModelOptionResolver.resolveModel(null, chatModel, explicitDefault, null))
                .isEqualTo(OpenAiChatOptions.DEFAULT_CHAT_MODEL);
    }

    @Test
    void fallsBackToGetOptionsAndSpringModelEnvVar() {
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.getOptions()).thenReturn(
                OpenAiChatOptions.builder().model("model-from-get-options").build());
        assertThat(ModelOptionResolver.resolveModel(null, chatModel, new MockEnvironment(), null))
                .isEqualTo("model-from-get-options");

        ChatModel emptyModel = mock(ChatModel.class);
        MockEnvironment env = new MockEnvironment()
                .withProperty("SPRING_AI_MODEL", "deepseek-v4-pro");
        assertThat(ModelOptionResolver.resolveModel(null, emptyModel, env, null))
                .isEqualTo("deepseek-v4-pro");
    }
}
