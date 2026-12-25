package uct8086.ai.eval.runner;

import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.OutcomeEvidence;

/**
 * Executes one read-only outcome DB query assertion and returns its evidence. Abstracted
 * so {@link OutcomeCollector} unit tests can mock DB execution without a real database.
 */
public interface OutcomeDbClient {

    OutcomeEvidence.DbCheckEvidence execute(EvalCase.DbQueryAssertion assertion,
                                            int maxRows, int timeoutSeconds);
}
