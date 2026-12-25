package uct8086.ai.eval.canary;

/**
 * Alert delivery abstraction for the scheduled canary. Implementations must never throw
 * into the scheduler/monitor; delivery problems are returned as
 * {@link AlertSendResult#FAILED} and recorded on the canary event row.
 */
public interface EvalAlertNotifier {

    AlertSendResult send(CanaryAlertPayload payload);
}
