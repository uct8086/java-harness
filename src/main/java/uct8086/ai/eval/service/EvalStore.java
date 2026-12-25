package uct8086.ai.eval.service;

import uct8086.ai.eval.persistence.EvalRunEntity;
import uct8086.ai.eval.persistence.EvalTrialEntity;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Persistence boundary for evaluation runs/trials. Production uses MyBatis-Plus/MySQL
 * ({@link MyBatisEvalStore}); tests use an in-memory implementation without DB.
 */
public interface EvalStore {

    void insertRun(EvalRunEntity run);

    void updateRun(EvalRunEntity run);

    Optional<EvalRunEntity> findRun(String id);

    List<EvalRunEntity> listRuns(int limit, int offset);

    Optional<EvalRunEntity> findLatestCompletedBaseline(String suiteId, String excludeRunId,
                                                        LocalDateTime createdAt);

    /** Runs of one A/B experiment ordered by creation (variant order). */
    List<EvalRunEntity> listRunsByExperiment(String experimentId);

    /** Runs that belong to any A/B experiment (optionally filtered by suite), newest first. */
    List<EvalRunEntity> listExperimentRuns(String suiteId);

    void insertTrial(EvalTrialEntity trial);

    void updateTrial(EvalTrialEntity trial);

    Optional<EvalTrialEntity> findTrial(String id);

    Optional<EvalTrialEntity> findTrialByKey(String runId, String caseId, int epoch);

    List<EvalTrialEntity> listTrials(String runId);

    /** All trials whose owning run belongs to the given suite (calibration aggregation). */
    List<EvalTrialEntity> listTrialsBySuiteId(String suiteId);

    List<EvalTrialEntity> listTrialsPaged(String runId, int limit, int offset,
                                          String verdict, String caseId);
}
