package uct8086.ai.eval.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.springframework.stereotype.Repository;
import uct8086.ai.eval.persistence.EvalRunEntity;
import uct8086.ai.eval.persistence.EvalRunMapper;
import uct8086.ai.eval.persistence.EvalTrialEntity;
import uct8086.ai.eval.persistence.EvalTrialMapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** MyBatis-Plus implementation of {@link EvalStore}. */
@Repository
public class MyBatisEvalStore implements EvalStore {

    private final EvalRunMapper runMapper;
    private final EvalTrialMapper trialMapper;

    public MyBatisEvalStore(EvalRunMapper runMapper, EvalTrialMapper trialMapper) {
        this.runMapper = runMapper;
        this.trialMapper = trialMapper;
    }

    @Override
    public void insertRun(EvalRunEntity run) {
        runMapper.insert(run);
    }

    @Override
    public void updateRun(EvalRunEntity run) {
        runMapper.updateById(run);
    }

    @Override
    public Optional<EvalRunEntity> findRun(String id) {
        return Optional.ofNullable(id == null ? null : runMapper.selectById(id));
    }

    @Override
    public List<EvalRunEntity> listRuns(int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        List<EvalRunEntity> rows = runMapper.findRecent(safeLimit, safeOffset);
        return rows == null ? List.of() : rows;
    }

    @Override
    public Optional<EvalRunEntity> findLatestCompletedBaseline(String suiteId, String excludeRunId,
                                                               LocalDateTime createdAt) {
        if (suiteId == null || createdAt == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(runMapper.findLatestCompletedBaseline(suiteId, excludeRunId, createdAt));
    }

    @Override
    public List<EvalRunEntity> listRunsByExperiment(String experimentId) {
        if (experimentId == null || experimentId.isBlank()) {
            return List.of();
        }
        List<EvalRunEntity> rows = runMapper.findByExperimentId(experimentId);
        return rows == null ? List.of() : rows;
    }

    @Override
    public List<EvalRunEntity> listExperimentRuns(String suiteId) {
        List<EvalRunEntity> rows = runMapper.findExperimentRuns(
                suiteId == null || suiteId.isBlank() ? null : suiteId.trim());
        return rows == null ? List.of() : rows;
    }

    @Override
    public void insertTrial(EvalTrialEntity trial) {
        trialMapper.insert(trial);
    }

    @Override
    public void updateTrial(EvalTrialEntity trial) {
        trialMapper.updateById(trial);
    }

    @Override
    public Optional<EvalTrialEntity> findTrial(String id) {
        return Optional.ofNullable(id == null ? null : trialMapper.selectById(id));
    }

    @Override
    public Optional<EvalTrialEntity> findTrialByKey(String runId, String caseId, int epoch) {
        return Optional.ofNullable(trialMapper.findByKey(runId, caseId, epoch));
    }

    @Override
    public List<EvalTrialEntity> listTrials(String runId) {
        List<EvalTrialEntity> rows = trialMapper.findByRunId(runId);
        return rows == null ? List.of() : rows;
    }

    @Override
    public List<EvalTrialEntity> listTrialsBySuiteId(String suiteId) {
        if (suiteId == null || suiteId.isBlank()) {
            return List.of();
        }
        List<EvalTrialEntity> rows = trialMapper.findBySuiteId(suiteId.trim());
        return rows == null ? List.of() : rows;
    }

    @Override
    public List<EvalTrialEntity> listTrialsPaged(String runId, int limit, int offset,
                                                 String verdict, String caseId) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        var query = Wrappers.<EvalTrialEntity>lambdaQuery()
                .eq(EvalTrialEntity::getRunId, runId);
        if (verdict != null && !verdict.isBlank()) {
            query.eq(EvalTrialEntity::getVerdict, verdict.trim());
        }
        if (caseId != null && !caseId.isBlank()) {
            query.eq(EvalTrialEntity::getCaseId, caseId.trim());
        }
        query.orderByAsc(EvalTrialEntity::getCaseId).orderByAsc(EvalTrialEntity::getEpoch)
                .last("LIMIT " + safeLimit + " OFFSET " + safeOffset);
        List<EvalTrialEntity> rows = trialMapper.selectList(query);
        return rows == null ? List.of() : rows;
    }
}
