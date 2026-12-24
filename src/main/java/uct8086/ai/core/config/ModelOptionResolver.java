package uct8086.ai.core.config;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.core.env.Environment;

/**
 * Single place to resolve the effective model name for Spring AI calls that build
 * explicit {@link OpenAiChatOptions} (LLM judge, conversation understanding, RAG rerank).
 *
 * <p>Spring AI's {@code OpenAiChatOptions.builder()} silently fills an omitted model with
 * its built-in default ({@code gpt-5-mini}). A prompt carrying explicit options bypasses
 * the model's default options, so that library default would override the configured
 * chat model (e.g. {@code deepseek-v4-pro}) and fail with provider 400 errors. This
 * resolver never returns the library default unless it was explicitly configured.
 *
 * <p>Priority:
 * <ol>
 *   <li>requested model (per-call override such as judge/understanding/rerank model);</li>
 *   <li>explicit main-model override {@code uct8086.ai.model};</li>
 *   <li>{@link ChatModel#getDefaultOptions()} (falling back to {@link ChatModel#getOptions()});</li>
 *   <li>Spring AI property {@code spring.ai.openai.chat.options.model} and the
 *       {@code SPRING_AI_MODEL} environment variable (visible through the Spring
 *       {@link Environment});</li>
 *   <li>otherwise {@code null} — the caller must fail explicitly instead of sending the
 *       library default model.</li>
 * </ol>
 */
public final class ModelOptionResolver {

    public static final String SPRING_CHAT_MODEL_PROPERTY = "spring.ai.openai.chat.options.model";
    public static final String MODEL_ENV_VAR = "SPRING_AI_MODEL";

    private ModelOptionResolver() {
    }

    /**
     * Resolve the effective model name, or {@code null} when nothing valid is configured.
     */
    public static String resolveModel(String requestedModel, ChatModel chatModel,
                                      Environment environment, String explicitMainModel) {
        String requested = trimToNull(requestedModel);
        if (requested != null) {
            return requested;
        }
        String mainOverride = trimToNull(explicitMainModel);
        if (mainOverride != null) {
            return mainOverride;
        }
        String springProperty = environmentProperty(environment, SPRING_CHAT_MODEL_PROPERTY);
        String envVar = environmentProperty(environment, MODEL_ENV_VAR);
        String fromChatModel = chatModelDefaultModel(chatModel);
        if (fromChatModel != null && !isSpringAiBuiltInDefault(fromChatModel)) {
            return fromChatModel;
        }
        // Honor the library default only when it was explicitly configured by the user.
        if (fromChatModel != null
                && (fromChatModel.equals(springProperty) || fromChatModel.equals(envVar))) {
            return fromChatModel;
        }
        if (springProperty != null) {
            return springProperty;
        }
        if (envVar != null) {
            return envVar;
        }
        return null;
    }

    /** Resolve without an explicit application main-model override. */
    public static String resolveModel(String requestedModel, ChatModel chatModel,
                                      Environment environment) {
        return resolveModel(requestedModel, chatModel, environment, null);
    }

    /** True when the model equals Spring AI's implicit {@code OpenAiChatOptions} default. */
    public static boolean isSpringAiBuiltInDefault(String model) {
        return model != null && OpenAiChatOptions.DEFAULT_CHAT_MODEL.equals(model.trim());
    }

    /** Read the model from the chat model's default/options, or {@code null}. */
    public static String chatModelDefaultModel(ChatModel chatModel) {
        if (chatModel == null) {
            return null;
        }
        try {
            ChatOptions options = chatModel.getDefaultOptions();
            String model = options == null ? null : trimToNull(options.getModel());
            if (model == null) {
                options = chatModel.getOptions();
                model = options == null ? null : trimToNull(options.getModel());
            }
            return model;
        } catch (Exception ignored) {
            // Custom ChatModel implementations may not expose options.
            return null;
        }
    }

    private static String environmentProperty(Environment environment, String key) {
        if (environment == null || key == null) {
            return null;
        }
        try {
            return trimToNull(environment.getProperty(key));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
