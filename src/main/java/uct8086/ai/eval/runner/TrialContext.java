package uct8086.ai.eval.runner;

import uct8086.ai.eval.model.TrialEvidence;

import java.nio.file.Path;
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
        List<TrialEvidence.TurnEvidence> turnSink,
        Path workspace,
        String agentModel,
        Double temperature,
        String systemPromptSuffix,
        String judgeModel
) {
    /** Backward-compatible constructor (no per-run model/prompt/judge overrides). */
    public TrialContext(String runId, String caseId, int epoch, Long userId, int timeoutMs,
                        List<TrialEvidence.TurnEvidence> turnSink, Path workspace) {
        this(runId, caseId, epoch, userId, timeoutMs, turnSink, workspace, null, null, null, null);
    }

    /** Backward-compatible constructor (no per-trial workspace sandbox). */
    public TrialContext(String runId, String caseId, int epoch, Long userId, int timeoutMs,
                        List<TrialEvidence.TurnEvidence> turnSink) {
        this(runId, caseId, epoch, userId, timeoutMs, turnSink, null, null, null, null, null);
    }
}
