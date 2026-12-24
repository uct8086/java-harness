package uct8086.ai.eval.model;

/**
 * Multi-state trial verdict (see docs/evaluation.md §Verdict 口径).
 *
 * <p>Counting rules:
 * <ul>
 *   <li>{@link #SCORED_PASS}/{@link #SCORED_FAIL}/{@link #LIMIT} are "scored" verdicts and
 *       enter both the success-rate denominator and coverage.</li>
 *   <li>{@link #ZEROED} is an explicit operator zero: it enters the success-rate
 *       denominator as a failure (c=0) but is reported separately and is not part of
 *       {@code scored = pass + fail + limit}.</li>
 *   <li>{@link #UNSCORED}/{@link #ERROR}/{@link #CANCELLED}/{@link #EXCLUDED} never enter
 *       the success-rate denominator; they are reported separately and coverage/gate
 *       rules make them visible.</li>
 * </ul>
 */
public enum Verdict {
    SCORED_PASS(true, true, true),
    SCORED_FAIL(true, false, true),
    UNSCORED(false, false, false),
    ERROR(false, false, false),
    LIMIT(true, false, true),
    CANCELLED(false, false, false),
    EXCLUDED(false, false, false),
    ZEROED(true, false, false);

    private final boolean inSuccessDenominator;
    private final boolean pass;
    private final boolean scoredForCoverage;

    Verdict(boolean inSuccessDenominator, boolean pass, boolean scoredForCoverage) {
        this.inSuccessDenominator = inSuccessDenominator;
        this.pass = pass;
        this.scoredForCoverage = scoredForCoverage;
    }

    /** Whether this trial enters the per-case success-rate denominator (n_i). */
    public boolean inSuccessDenominator() {
        return inSuccessDenominator;
    }

    public boolean isPass() {
        return pass;
    }

    /** Whether this verdict contributes to {@code scored = pass + fail + limit}. */
    public boolean countsForCoverage() {
        return scoredForCoverage;
    }

    /** Execution-level terminal verdicts are preserved across offline rescoring. */
    public boolean isExecutionTerminal() {
        return this == ERROR || this == LIMIT || this == CANCELLED || this == EXCLUDED || this == ZEROED;
    }
}
