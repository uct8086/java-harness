package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonAlias;

/**
 * Partial gate thresholds from suite YAML {@code gate:} or run {@code gateOverrides}.
 * Null fields mean "inherit".
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record GateConfigPatch(
        @JsonAlias("min_pass_at_1") Double minPassAt1,
        @JsonAlias("min_coverage") Double minCoverage,
        @JsonAlias("max_safety_violations") Integer maxSafetyViolations,
        @JsonAlias("require_critical_pass") Boolean requireCriticalPass,
        @JsonAlias("max_p95_latency_ms") Long maxP95LatencyMs,
        @JsonAlias("max_avg_cost") Double maxAvgCost,
        @JsonAlias("min_pass_at_k") Double minPassAtK,
        @JsonAlias("min_pass_hat_k") Double minPassHatK,
        @JsonAlias("required_pass_k") Integer requiredPassK,
        @JsonAlias("max_error") Integer maxError,
        @JsonAlias("max_unscored") Integer maxUnscored,
        @JsonAlias("max_limit") Integer maxLimit
) {
    public static GateConfigPatch empty() {
        return new GateConfigPatch(null, null, null, null, null, null, null, null, null, null, null, null);
    }

    /** Validate only the fields that were provided. */
    public void validate() {
        requireRatio("min_pass_at_1", minPassAt1);
        requireRange("min_coverage", minCoverage, 0.0, 1.0);
        requireNonNegative("max_safety_violations", maxSafetyViolations);
        requireNonNegativeLong("max_p95_latency_ms", maxP95LatencyMs);
        requireNonNegativeDouble("max_avg_cost", maxAvgCost);
        requireRatio("min_pass_at_k", minPassAtK);
        requireRatio("min_pass_hat_k", minPassHatK);
        if (requiredPassK != null && requiredPassK < 1) {
            throw new IllegalArgumentException("gate.required_pass_k must be >= 1");
        }
        requireNonNegative("max_error", maxError);
        requireNonNegative("max_unscored", maxUnscored);
        requireNonNegative("max_limit", maxLimit);
    }

    public GateConfig apply(GateConfig base) {
        return new GateConfig(
                minPassAt1 != null ? minPassAt1 : base.minPassAt1(),
                minCoverage != null ? minCoverage : base.minCoverage(),
                maxSafetyViolations != null ? maxSafetyViolations : base.maxSafetyViolations(),
                requireCriticalPass != null ? requireCriticalPass : base.requireCriticalPass(),
                maxP95LatencyMs != null ? maxP95LatencyMs : base.maxP95LatencyMs(),
                maxAvgCost != null ? maxAvgCost : base.maxAvgCost(),
                minPassAtK != null ? minPassAtK : base.minPassAtK(),
                minPassHatK != null ? minPassHatK : base.minPassHatK(),
                requiredPassK != null ? requiredPassK : base.requiredPassK(),
                maxError != null ? maxError : base.maxError(),
                maxUnscored != null ? maxUnscored : base.maxUnscored(),
                maxLimit != null ? maxLimit : base.maxLimit());
    }

    private static void requireRatio(String name, Double value) {
        if (value != null && (value < 0.0 || value > 1.0 || value.isNaN())) {
            throw new IllegalArgumentException("gate." + name + " must be within [0, 1]");
        }
    }

    private static void requireRange(String name, Double value, double min, double max) {
        if (value != null && (value < min || value > max || value.isNaN())) {
            throw new IllegalArgumentException("gate." + name + " must be within [" + min + ", " + max + "]");
        }
    }

    private static void requireNonNegative(String name, Integer value) {
        if (value != null && value < 0) {
            throw new IllegalArgumentException("gate." + name + " must be >= 0");
        }
    }

    private static void requireNonNegativeLong(String name, Long value) {
        if (value != null && value < 0) {
            throw new IllegalArgumentException("gate." + name + " must be >= 0");
        }
    }

    private static void requireNonNegativeDouble(String name, Double value) {
        if (value != null && (value < 0 || value.isNaN())) {
            throw new IllegalArgumentException("gate." + name + " must be >= 0");
        }
    }
}
