package uct8086.ai.eval.grader;

import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.config.ModelOptionResolver;

import java.util.List;

/**
 * Default judge client backed by the configured Spring AI {@link ChatModel}. When
 * {@code uct8086.ai.eval.judge-model} is set it overrides only the model name for the
 * judge call (temperature=0), keeping the same provider/base URL/key from configuration.
 * When it is blank the effective main model is resolved explicitly via
 * {@link ModelOptionResolver} and always set on the request options, because building
 * {@link OpenAiChatOptions} without a model silently falls back to Spring AI's built-in
 * {@code gpt-5-mini} default instead of inheriting the chat model's configured model.
 */
@Component
public class SpringAiJudgeClient implements JudgeClient {

    private final ChatModel chatModel;
    private final HarnessProperties properties;
    private final Environment environment;

    public SpringAiJudgeClient(@Qualifier("openAiChatModel") ChatModel chatModel,
                               HarnessProperties properties,
                               Environment environment) {
        this.chatModel = chatModel;
        this.properties = properties;
        this.environment = environment;
    }

    @Override
    public JudgeResponse complete(JudgeRequest request) {
        String model = ModelOptionResolver.resolveModel(
                request == null ? null : request.model(),
                chatModel,
                environment,
                properties == null ? null : properties.getModel());
        if (model == null) {
            throw new IllegalStateException(
                    "no judge model resolved: uct8086.ai.eval.judge-model is blank, the chat model "
                            + "default options has no valid model, and "
                            + ModelOptionResolver.SPRING_CHAT_MODEL_PROPERTY + " / "
                            + ModelOptionResolver.MODEL_ENV_VAR + " is not configured");
        }
        int maxTokens = request == null ? 1024 : request.maxTokens();
        double temperature = request == null ? 0.0 : request.temperature();
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(model)
                .temperature(temperature)
                .maxTokens(maxTokens)
                .build();
        Prompt prompt = new Prompt(
                List.of(new SystemMessage(request.systemPrompt()), new UserMessage(request.userPrompt())),
                options);
        ChatResponse response = chatModel.call(prompt);
        String content = "";
        if (response != null && response.getResult() != null
                && response.getResult().getOutput() != null
                && response.getResult().getOutput().getText() != null) {
            content = response.getResult().getOutput().getText();
        }
        long input = 0;
        long output = 0;
        if (response != null && response.getMetadata() != null
                && response.getMetadata().getUsage() != null) {
            var usage = response.getMetadata().getUsage();
            input = usage.getPromptTokens();
            output = usage.getCompletionTokens() != null ? usage.getCompletionTokens() : 0L;
        }
        String responseModel = null;
        if (response != null && response.getMetadata() != null
                && response.getMetadata().getModel() != null
                && !response.getMetadata().getModel().isBlank()) {
            responseModel = response.getMetadata().getModel().trim();
        }
        return new JudgeResponse(content, input, output,
                responseModel != null ? responseModel : model);
    }
}
