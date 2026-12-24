package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Verdict counts and ratio definitions:
 * <ul>
 *   <li>{@code scored = pass + fail + limit} (valid success-rate verdicts)</li>
 *   <li>{@code coverage = scored / planned} (gate coverage; UNSCORED/ERROR/CANCELLED are visible but not scored)</li>
 *   <li>{@code scoredRatio = scored / (planned - cancelled - excluded)} (among attempted trials)</li>
 *   <li>{@code validRatio = (planned - error - cancelled - excluded) / planned} (trials with collected evidence)</li>
 * </ul>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RunCounts(
        int planned,
        int pass,
        int fail,
        int error,
        int limit,
        int unscored,
        int cancelled,
        int excluded,
        int zeroed,
        int scored,
        double coverage,
        Double scoredRatio,
        double validRatio
) {
}
