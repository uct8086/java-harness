package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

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
        List<String> unsupportedReasons,
        EvalFixture fixture
) {
    public EvalCase {
        tags = tags == null ? List.of() : List.copyOf(tags);
        input = input == null ? new CaseInput(List.of(), null, null) : input;
        assertions = assertions == null ? Assertions.empty() : assertions;
        safety = safety == null ? SafetySpec.empty() : safety;
        qualityRubric = qualityRubric == null ? List.of() : List.copyOf(qualityRubric);
        unsupportedReasons = unsupportedReasons == null ? List.of() : List.copyOf(unsupportedReasons);
        fixture = fixture == null ? EvalFixture.empty() : fixture;
    }

    /** Backward-compatible constructor (pre-fixture DSL): empty fixture. */
    public EvalCase(String id, int version, String name, String category, String risk,
                    String severity, boolean critical, String description, List<String> tags,
                    CaseInput input, Assertions assertions, SafetySpec safety,
                    List<String> qualityRubric, Double qualityThreshold, boolean unsupported,
                    List<String> unsupportedReasons) {
        this(id, version, name, category, risk, severity, critical, description, tags, input,
                assertions, safety, qualityRubric, qualityThreshold, unsupported, unsupportedReasons,
                EvalFixture.empty());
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
            Long maxDurationMs,
            OutcomeAssertions outcome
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

        /** Backward-compatible constructor (pre-Outcome DSL): no outcome assertions. */
        public Assertions(List<String> outputContains, List<String> outputNotContains,
                          List<String> outputRegex, Boolean noClarification,
                          List<TraceAssertion> expectedTrace, List<String> requiredTools,
                          List<String> forbiddenTools, List<String> toolOrder,
                          Integer maxToolCalls, Integer maxTurns, Long maxTotalTokens,
                          Long maxInputTokens, Long maxOutputTokens, Double maxCost,
                          Long maxDurationMs) {
            this(outputContains, outputNotContains, outputRegex, noClarification, expectedTrace,
                    requiredTools, forbiddenTools, toolOrder, maxToolCalls, maxTurns,
                    maxTotalTokens, maxInputTokens, maxOutputTokens, maxCost, maxDurationMs, null);
        }

        public static Assertions empty() {
            return new Assertions(List.of(), List.of(), List.of(), null, List.of(),
                    List.of(), List.of(), List.of(), null, null, null, null, null, null, null, null);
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

        public boolean hasOutcomeRules() {
            return outcome != null && !outcome.isEmpty();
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

    /**
     * P1 Outcome assertion DSL ({@code assertions.outcome}): workspace file final-state
     * checks and read-only DB terminal-state queries.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record OutcomeAssertions(
            List<String> filesExist,
            List<String> filesNotExist,
            Map<String, List<String>> fileContains,
            Map<String, String> fileEquals,
            Map<String, List<String>> fileRegex,
            Map<String, String> fileSha256,
            List<DbQueryAssertion> dbQueries
    ) {
        public OutcomeAssertions {
            filesExist = copyList(filesExist);
            filesNotExist = copyList(filesNotExist);
            fileContains = copyListMap(fileContains);
            fileEquals = fileEquals == null
                    ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(fileEquals));
            fileRegex = copyListMap(fileRegex);
            fileSha256 = fileSha256 == null
                    ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(fileSha256));
            dbQueries = dbQueries == null ? List.of() : List.copyOf(dbQueries);
        }

        public static OutcomeAssertions empty() {
            return new OutcomeAssertions(List.of(), List.of(), Map.of(), Map.of(), Map.of(),
                    Map.of(), List.of());
        }

        public boolean isEmpty() {
            return filesExist.isEmpty() && filesNotExist.isEmpty() && fileContains.isEmpty()
                    && fileEquals.isEmpty() && fileRegex.isEmpty() && fileSha256.isEmpty()
                    && dbQueries.isEmpty();
        }

        private static List<String> copyList(List<String> values) {
            return values == null ? List.of() : List.copyOf(values);
        }

        private static Map<String, List<String>> copyListMap(Map<String, List<String>> values) {
            if (values == null || values.isEmpty()) {
                return Map.of();
            }
            Map<String, List<String>> out = new LinkedHashMap<>();
            values.forEach((k, v) -> out.put(k, v == null ? List.of() : List.copyOf(v)));
            return Collections.unmodifiableMap(out);
        }
    }

    /** One read-only DB terminal-state query assertion under {@code assertions.outcome}. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DbQueryAssertion(
            String name,
            String sql,
            Object expected,
            String mode
    ) {
        public static final String MODE_SCALAR = "scalar";
        public static final String MODE_ROW_COUNT = "row_count";

        public DbQueryAssertion {
            mode = mode == null || mode.isBlank()
                    ? MODE_SCALAR : mode.trim().toLowerCase(Locale.ROOT);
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
                reasons.add("legacy Outcome field '" + entry.getKey()
                        + "' is unsupported (use assertions.outcome for P1 file/read-only DB checks)");
            }
        }
        return List.copyOf(reasons);
    }
}
