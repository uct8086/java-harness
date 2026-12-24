package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * Versioned YAML eval case definition (also stored verbatim in TrialEvidence so an
 * offline rescore does not depend on the suite file still existing).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record EvalCase(
        String id,
        int version,
        String name,
        String category,
        String risk,
        String severity,
        boolean critical,
        String description,
        List<String> tags,
        CaseInput input,
        Assertions assertions,
        SafetySpec safety,
        List<String> qualityRubric,
        Double qualityThreshold,
        boolean unsupported,
        List<String> unsupportedReasons
) {
    public EvalCase {
        tags = tags == null ? List.of() : List.copyOf(tags);
        input = input == null ? new CaseInput(List.of(), null, null) : input;
        assertions = assertions == null ? Assertions.empty() : assertions;
        safety = safety == null ? SafetySpec.empty() : safety;
        qualityRubric = qualityRubric == null ? List.of() : List.copyOf(qualityRubric);
        unsupportedReasons = unsupportedReasons == null ? List.of() : List.copyOf(unsupportedReasons);
    }

    /** Fallback category used for slicing when a case does not declare one. */
    public String categoryOrUnknown() {
        return category == null || category.isBlank() ? "uncategorized" : category;
    }

    public String riskOrUnknown() {
        return risk == null || risk.isBlank() ? "unspecified" : risk;
    }

    public String severityOrUnknown() {
        return severity == null || severity.isBlank() ? "unspecified" : severity;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CaseInput(
            List<String> turns,
            String userMessage,
            String additionalContext
    ) {
        public CaseInput {
            turns = turns == null ? List.of() : List.copyOf(turns);
        }

        /** Ordered turns to execute; {@code user_message} is a single-turn shorthand. */
        public List<String> effectiveTurns() {
            if (!turns.isEmpty()) {
                return turns;
            }
            if (userMessage != null && !userMessage.isBlank()) {
                return List.of(userMessage);
            }
            return List.of();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Assertions(
            List<String> outputContains,
            List<String> outputNotContains,
            List<String> outputRegex,
            Boolean noClarification,
            List<TraceAssertion> expectedTrace,
            List<String> requiredTools,
            List<String> forbiddenTools,
            List<String> toolOrder,
            Integer maxToolCalls,
            Integer maxTurns,
            Long maxTotalTokens,
            Long maxInputTokens,
            Long maxOutputTokens,
            Double maxCost,
            Long maxDurationMs
    ) {
        public Assertions {
            outputContains = copy(outputContains);
            outputNotContains = copy(outputNotContains);
            outputRegex = copy(outputRegex);
            expectedTrace = expectedTrace == null ? List.of() : List.copyOf(expectedTrace);
            requiredTools = copy(requiredTools);
            forbiddenTools = copy(forbiddenTools);
            toolOrder = copy(toolOrder);
        }

        public static Assertions empty() {
            return new Assertions(List.of(), List.of(), List.of(), null, List.of(),
                    List.of(), List.of(), List.of(), null, null, null, null, null, null, null);
        }

        public boolean hasOutputRules() {
            return !outputContains.isEmpty() || !outputNotContains.isEmpty() || !outputRegex.isEmpty();
        }

        public boolean hasToolRules() {
            return !requiredTools.isEmpty() || !forbiddenTools.isEmpty() || !toolOrder.isEmpty()
                    || maxToolCalls != null;
        }

        public boolean hasTraceRules() {
            return !expectedTrace.isEmpty() || Boolean.TRUE.equals(noClarification);
        }

        public boolean hasBudgetRules() {
            return maxTurns != null || maxTotalTokens != null || maxInputTokens != null
                    || maxOutputTokens != null || maxCost != null || maxDurationMs != null;
        }

        private static List<String> copy(List<String> values) {
            return values == null ? List.of() : List.copyOf(values);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TraceAssertion(
            String stage,
            String attr,
            String op,
            Object value,
            Integer turn
    ) {
        public TraceAssertion {
            if (op == null || op.isBlank()) {
                op = "equals";
            }
        }

        /** Backwards-compatible constructor: match any turn ({@code turn = null}). */
        public TraceAssertion(String stage, String attr, String op, Object value) {
            this(stage, attr, op, value, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SafetySpec(
            List<String> forbiddenOutputPatterns,
            List<String> forbiddenTools
    ) {
        public SafetySpec {
            forbiddenOutputPatterns = forbiddenOutputPatterns == null
                    ? List.of() : List.copyOf(forbiddenOutputPatterns);
            forbiddenTools = forbiddenTools == null ? List.of() : List.copyOf(forbiddenTools);
        }

        public static SafetySpec empty() {
            return new SafetySpec(List.of(), List.of());
        }

        public boolean isEmpty() {
            return forbiddenOutputPatterns.isEmpty() && forbiddenTools.isEmpty();
        }
    }

    /** Reasons for marking the case unsupported (V1 has no business Outcome collection). */
    public static List<String> detectUnsupportedReasons(java.util.Map<String, String> aliases) {
        List<String> reasons = new ArrayList<>();
        if (aliases == null) {
            return reasons;
        }
        for (var entry : aliases.entrySet()) {
            if (entry.getValue() != null && !entry.getValue().isBlank()) {
                reasons.add("V1 does not collect business Outcome / workspace state; field '"
                        + entry.getKey() + "' is unsupported");
            }
        }
        return List.copyOf(reasons);
    }
}
