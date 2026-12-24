package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** pass@k or pass^k macro metric with eligible/unscored case counts and bootstrap CI. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record KStats(
        int k,
        Double value,
        int eligibleCases,
        int unscoredCases,
        ConfidenceInterval bootstrapCi
) {
}
