package uct8086.ai.eval.canary;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;

/**
 * Shared canary current-run state stored in Redis key
 * {@code harness:eval:canary:current} (owner-scoped, TTL-bounded) so every replica's
 * {@code GET /api/eval/canary/status} sees the same running runId/trigger/owner.
 *
 * <p>{@code owner} is an internal compare-and-clear token (instanceId + random suffix)
 * and is never exposed through the status API; {@code ownerInstance} is the instance id
 * shown for diagnostics.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CanaryRuntimeState(
        String runId,
        Instant startedAt,
        String trigger,
        String owner,
        String ownerInstance,
        String status
) {
    public CanaryRuntimeState {
        status = status == null || status.isBlank() ? "RUNNING" : status;
    }
}
