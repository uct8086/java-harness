package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * Aggregated run metrics (no single composite score: correctness, safety, cost and
 * latency are reported separately).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RunMetrics(
        RunCounts counts,
        Double passAt1,
        int eligibleCases,
        int skippedCases,
        ConfidenceInterval passAt1BootstrapCi,
        Double trialPassRate,
        ConfidenceInterval trialPassRateWilsonCi,
        KStats passAtK,
        KStats passHatK,
        List<SliceMetrics> slices,
        SafetyStats safety,
        double totalCost,
        Double avgCostPerTrial,
        Double costPerSuccess,
        Double judgeCost,
        long inputTokens,
        long outputTokens,
        long totalTokens,
        Double avgDurationMs,
        Double p95DurationMs,
        int p95NearestRank,
        List<String> unsupportedCases,
        int bootstrapSamples,
        long bootstrapSeed
) {
    public RunMetrics {
        slices = slices == null ? List.of() : List.copyOf(slices);
        unsupportedCases = unsupportedCases == null ? List.of() : List.copyOf(unsupportedCases);
    }
}
