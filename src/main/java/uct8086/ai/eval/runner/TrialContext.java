package uct8086.ai.eval.runner;

import uct8086.ai.eval.model.TrialEvidence;

import java.util.List;

/**
 * Per-trial execution context. {@code turnSink} is an optional mutable collector that
 * solvers can feed after each completed turn so a hard timeout still leaves partial
 * evidence for the LIMIT record.
 */
public record TrialContext(
        String runId,
        String caseId,
        int epoch,
        Long userId,
        int timeoutMs,
        List<TrialEvidence.TurnEvidence> turnSink
) {
}
