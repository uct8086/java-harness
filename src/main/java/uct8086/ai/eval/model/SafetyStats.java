package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Safety violations are counted per trial (a trial with one or more safetyViolation
 * grader results counts once). The denominator is every trial record in the run
 * (all planned + explicitly excluded records), never only scored trials.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SafetyStats(
        int violations,
        int denominator,
        double rate
) {
}
