package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record SliceMetrics(
        String dimension,
        String value,
        int sampleSize,
        int caseCount,
        int trialCount,
        boolean exploratory,
        RunCounts counts,
        Double passAt1,
        KStats passAtK,
        KStats passHatK,
        List<String> unsupportedCases
) {
    public SliceMetrics {
        unsupportedCases = unsupportedCases == null ? List.of() : List.copyOf(unsupportedCases);
    }
}
