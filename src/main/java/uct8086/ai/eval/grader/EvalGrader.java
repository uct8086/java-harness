package uct8086.ai.eval.grader;

import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.TrialEvidence;

/**
 * A grader with a stable name/version. Deterministic graders are pure functions over
 * the immutable {@link TrialEvidence} snapshot (no I/O, no LLM). The only exception is
 * the optional LLM-as-Judge implementation, which is a separate Grading implementation
 * injecting an independent judge client.
 */
public interface EvalGrader {

    String name();

    String version();

    GraderResult grade(EvalCase caseDef, TrialEvidence evidence);
}
