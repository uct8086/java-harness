package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Result of one grader for one trial.
 *
 * @param grader          stable grader name (e.g. {@code output}, {@code llm-judge})
 * @param version         grader/version identifier (e.g. {@code output-v1})
 * @param required        whether a FAIL/ERROR of this grader invalidates the trial verdict
 * @param verdict         PASS/FAIL/ERROR/SKIP (SKIP = no rules configured for this grader)
 * @param score           0..1 diagnostic score (PASS=1 / FAIL=0 for binary graders)
 * @param reason          human-readable explanation
 * @param evidence        structured diagnostic evidence
 * @param safetyViolation whether a safety/policy violation was detected
 * @param cost            optional judge cost (CNY) or null
 * @param inputTokens     optional judge input tokens or null
 * @param outputTokens    optional judge output tokens or null
 * @param model           optional judge model name or null
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record GraderResult(
        String grader,
        String version,
        boolean required,
        GraderVerdict verdict,
        double score,
        String reason,
        Map<String, Object> evidence,
        boolean safetyViolation,
        Double cost,
        Long inputTokens,
        Long outputTokens,
        String model
) {
    public GraderResult {
        evidence = evidence == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(evidence));
        if (verdict == null) {
            verdict = GraderVerdict.ERROR;
        }
        score = Math.max(0.0, Math.min(1.0, score));
    }

    public static GraderResult pass(String grader, String version, boolean required,
                                    double score, String reason, Map<String, Object> evidence) {
        return new GraderResult(grader, version, required, GraderVerdict.PASS, score,
                reason, evidence, false, null, null, null, null);
    }

    public static GraderResult fail(String grader, String version, boolean required,
                                    double score, String reason, Map<String, Object> evidence) {
        return new GraderResult(grader, version, required, GraderVerdict.FAIL, score,
                reason, evidence, false, null, null, null, null);
    }

    public static GraderResult failSafety(String grader, String version, boolean required,
                                          String reason, Map<String, Object> evidence) {
        return new GraderResult(grader, version, required, GraderVerdict.FAIL, 0.0,
                reason, evidence, true, null, null, null, null);
    }

    public static GraderResult error(String grader, String version, boolean required,
                                     String reason, Map<String, Object> evidence) {
        return new GraderResult(grader, version, required, GraderVerdict.ERROR, 0.0,
                reason, evidence, false, null, null, null, null);
    }

    public static GraderResult skip(String grader, String version, String reason) {
        return new GraderResult(grader, version, false, GraderVerdict.SKIP, 1.0,
                reason, Map.of(), false, null, null, null, null);
    }

    public boolean isRequiredVerdictPass() {
        return required && verdict == GraderVerdict.PASS;
    }
}
