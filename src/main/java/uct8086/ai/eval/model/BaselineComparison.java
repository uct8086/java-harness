package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/** Candidate-vs-baseline deltas and explicit regression flags (same-suite only). */
@JsonIgnoreProperties(ignoreUnknown = true)
public record BaselineComparison(
        String baselineRunId,
        String baselineSuiteId,
        boolean compatible,
        Double passAt1Delta,
        Double passAtKDelta,
        Double passHatKDelta,
        Double coverageDelta,
        Integer safetyViolationDelta,
        Double avgCostDelta,
        Double p95LatencyDelta,
        Double costPerSuccessDelta,
        boolean regression,
        List<String> regressions
) {
    public BaselineComparison {
        regressions = regressions == null ? List.of() : List.copyOf(regressions);
    }
}
