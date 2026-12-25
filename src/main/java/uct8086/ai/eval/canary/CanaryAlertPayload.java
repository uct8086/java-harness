package uct8086.ai.eval.canary;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * Structured webhook payload ({@code alert-format=json}) and input for the human-readable
 * Slack summary ({@code alert-format=slack}). All values come from the run detail and
 * contain no credentials or user secrets.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CanaryAlertPayload(
        String suiteId,
        String runId,
        String runName,
        String triggeredBy,
        Boolean gatePassed,
        Double passAt1,
        Double passAtK,
        Double passAtHatK,
        Double coverage,
        Integer safetyViolations,
        String baselineRunId,
        Boolean baselineRegression,
        List<String> alertReasons,
        String timestamp,
        String dashboardUrl
) {
    public CanaryAlertPayload {
        alertReasons = alertReasons == null ? List.of() : List.copyOf(alertReasons);
    }
}
