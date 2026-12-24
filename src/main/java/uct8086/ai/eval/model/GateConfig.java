package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Effective gate thresholds for a run (all defaults resolved).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record GateConfig(
        Double minPassAt1,
        double minCoverage,
        int maxSafetyViolations,
        boolean requireCriticalPass,
        Long maxP95LatencyMs,
        Double maxAvgCost,
        Double minPassAtK,
        Double minPassHatK,
        int requiredPassK,
        Integer maxError,
        Integer maxUnscored,
        Integer maxLimit
) {
    public static GateConfig defaults(double minCoverage, int maxSafetyViolations,
                                      boolean requireCriticalPass, int requiredPassK) {
        return new GateConfig(null, minCoverage, maxSafetyViolations, requireCriticalPass,
                null, null, null, null, requiredPassK, null, null, null);
    }
}
