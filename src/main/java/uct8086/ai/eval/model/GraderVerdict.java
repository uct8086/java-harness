package uct8086.ai.eval.model;

/** Deterministic grader outcome. ERROR is a grader/infrastructure failure, never a model 0. */
public enum GraderVerdict {
    PASS,
    FAIL,
    ERROR,
    SKIP
}
