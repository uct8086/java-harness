package uct8086.ai.eval.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import uct8086.ai.eval.api.EvalApiModels.RunSummary;

import java.time.Instant;
import java.util.List;

/** Stable REST DTO contract for the B2 canary endpoints ({@code /api/eval/canary/*}). */
public final class EvalCanaryModels {

    private EvalCanaryModels() {
    }

    /** Response of POST /api/eval/canary/run (200). Concurrent triggers return 409 instead. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CanaryTriggerResult(boolean accepted, RunSummary run) {
    }

    /** One recorded canary event (eval_canary_event row) exposed to the API/UI. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CanaryEventView(
            Long id,
            String runId,
            String suiteId,
            String triggeredBy,
            boolean alertTriggered,
            List<String> alertReasons,
            String webhookStatus,
            String webhookError,
            Double passAt1,
            Boolean gatePassed,
            Instant createdAt
    ) {
        public CanaryEventView {
            alertReasons = alertReasons == null ? List.of() : List.copyOf(alertReasons);
        }
    }

    /** Response of GET /api/eval/canary/status. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CanaryStatus(
            boolean enabled,
            String cron,
            String suiteId,
            int epochs,
            boolean webhookConfigured,
            String alertFormat,
            long alertCooldownSeconds,
            boolean running,
            String currentRunId,
            CanaryEventView lastEvent,
            List<CanaryEventView> recentEvents,
            Instant currentRunStartedAt,
            String currentTrigger,
            String currentOwnerInstance,
            String currentRunStatus
    ) {
        public CanaryStatus {
            recentEvents = recentEvents == null ? List.of() : List.copyOf(recentEvents);
        }

        /** Backward-compatible constructor (pre shared runtime state fields). */
        public CanaryStatus(boolean enabled, String cron, String suiteId, int epochs,
                            boolean webhookConfigured, String alertFormat,
                            long alertCooldownSeconds, boolean running, String currentRunId,
                            CanaryEventView lastEvent, List<CanaryEventView> recentEvents) {
            this(enabled, cron, suiteId, epochs, webhookConfigured, alertFormat,
                    alertCooldownSeconds, running, currentRunId, lastEvent, recentEvents,
                    null, null, null, null);
        }
    }
}
