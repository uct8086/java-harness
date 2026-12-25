package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Normalized per-run evaluation overrides (single-run API or A/B variant). Every field
 * is optional; {@code null} means "use the configured default / existing behavior".
 * Instances are immutable and scoped to exactly one run, so concurrent runs with
 * different overrides never interfere.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record EvalRunOverrides(
        String agentModel,
        String judgeModel,
        Double temperature,
        String systemPromptSuffix,
        String promptVariant,
        String variantName
) {
    public EvalRunOverrides(String agentModel, String judgeModel, Double temperature,
                            String systemPromptSuffix, String promptVariant) {
        this(agentModel, judgeModel, temperature, systemPromptSuffix, promptVariant, null);
    }

    public static EvalRunOverrides empty() {
        return new EvalRunOverrides(null, null, null, null, null, null);
    }

    public boolean isEmpty() {
        return agentModel == null && judgeModel == null && temperature == null
                && systemPromptSuffix == null && promptVariant == null && variantName == null;
    }
}
