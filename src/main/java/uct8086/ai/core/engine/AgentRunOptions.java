package uct8086.ai.core.engine;

/**
 * Optional per-run execution overrides (used by evaluation single-run overrides and
 * A/B experiment variants). They are applied only to the current {@code AgentEngine}
 * call and never mutate global configuration, so concurrent runs stay isolated.
 *
 * @param model              explicit chat model name for this run (blank = configured default)
 * @param temperature        explicit sampling temperature (0..2, null = configured default)
 * @param systemPromptSuffix optional text appended to the assembled system prompt
 */
public record AgentRunOptions(
        String model,
        Double temperature,
        String systemPromptSuffix
) {
    public static final AgentRunOptions NONE = new AgentRunOptions(null, null, null);

    public static AgentRunOptions of(String model, Double temperature, String systemPromptSuffix) {
        String normalizedModel = model == null || model.isBlank() ? null : model.trim();
        String normalizedSuffix = systemPromptSuffix == null || systemPromptSuffix.isBlank()
                ? null : systemPromptSuffix;
        return new AgentRunOptions(normalizedModel, temperature, normalizedSuffix);
    }

    public boolean isEmpty() {
        return model == null && temperature == null && systemPromptSuffix == null;
    }
}
