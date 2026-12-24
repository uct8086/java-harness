package uct8086.ai.eval.runner;

import uct8086.ai.eval.model.EvalCase;

/**
 * Solver abstraction: executes one trial of one case and returns collected evidence
 * (turns, final output, tool calls, usage, duration, trace ids). Tests use fake solvers;
 * production uses {@link AgentEngineEvalSolver}.
 */
public interface EvalSolver {

    TrialExecution execute(EvalCase caseDef, TrialContext ctx);
}
