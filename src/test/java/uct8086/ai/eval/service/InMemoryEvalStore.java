package uct8086.ai.eval.service;

import uct8086.ai.eval.persistence.EvalRunEntity;
import uct8086.ai.eval.persistence.EvalTrialEntity;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** In-memory EvalStore for service tests (no MySQL). */
class InMemoryEvalStore implements EvalStore {

    private final Map<String, EvalRunEntity> runs = new LinkedHashMap<>();
    private final Map<String, EvalTrialEntity> trials = new LinkedHashMap<>();
    private final Map<String, String> trialKeys = new LinkedHashMap<>();

    @Override
    public synchronized void insertRun(EvalRunEntity run) {
        runs.put(run.getId(), copyRun(run));
    }

    @Override
    public synchronized void updateRun(EvalRunEntity run) {
        runs.put(run.getId(), copyRun(run));
    }

    @Override
    public synchronized Optional<EvalRunEntity> findRun(String id) {
        EvalRunEntity e = runs.get(id);
        return e == null ? Optional.empty() : Optional.of(copyRun(e));
    }

    @Override
    public synchronized List<EvalRunEntity> listRuns(int limit, int offset) {
        return runs.values().stream()
                .map(this::copyRun)
                .sorted(Comparator.comparing(EvalRunEntity::getCreatedAt,
                                Comparator.nullsLast(Comparator.naturalOrder())).reversed()
                        .thenComparing(EvalRunEntity::getId, Comparator.reverseOrder()))
                .skip(Math.max(0, offset))
                .limit(Math.max(0, limit))
                .toList();
    }

    @Override
    public synchronized Optional<EvalRunEntity> findLatestCompletedBaseline(String suiteId, String excludeRunId,
                                                                           LocalDateTime createdAt) {
        return runs.values().stream()
                .filter(r -> suiteId != null && suiteId.equals(r.getSuiteId()))
                .filter(r -> "COMPLETED".equals(r.getStatus()))
                .filter(r -> !r.getId().equals(excludeRunId))
                .filter(r -> r.getCreatedAt() != null && createdAt != null
                        && !r.getCreatedAt().isAfter(createdAt))
                .sorted(Comparator.comparing(EvalRunEntity::getCreatedAt).reversed()
                        .thenComparing(EvalRunEntity::getId, Comparator.reverseOrder()))
                .findFirst()
                .map(this::copyRun);
    }

    @Override
    public synchronized List<EvalRunEntity> listRunsByExperiment(String experimentId) {
        if (experimentId == null || experimentId.isBlank()) {
            return List.of();
        }
        return runs.values().stream()
                .filter(r -> experimentId.equals(r.getExperimentId()))
                .map(this::copyRun)
                .sorted(Comparator.comparing(EvalRunEntity::getCreatedAt,
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(EvalRunEntity::getId))
                .toList();
    }

    @Override
    public synchronized List<EvalRunEntity> listExperimentRuns(String suiteId) {
        String suiteFilter = suiteId == null || suiteId.isBlank() ? null : suiteId.trim();
        return runs.values().stream()
                .filter(r -> r.getExperimentId() != null && !r.getExperimentId().isBlank())
                .filter(r -> suiteFilter == null || suiteFilter.equals(r.getSuiteId()))
                .map(this::copyRun)
                .sorted(Comparator.comparing(EvalRunEntity::getCreatedAt,
                                Comparator.nullsLast(Comparator.naturalOrder())).reversed()
                        .thenComparing(EvalRunEntity::getId, Comparator.reverseOrder()))
                .toList();
    }

    @Override
    public synchronized void insertTrial(EvalTrialEntity trial) {
        String key = trial.getRunId() + "|" + trial.getCaseId() + "|" + trial.getEpoch();
        if (trialKeys.containsKey(key)) {
            throw new IllegalStateException("duplicate trial key " + key);
        }
        trials.put(trial.getId(), copyTrial(trial));
        trialKeys.put(key, trial.getId());
    }

    @Override
    public synchronized void updateTrial(EvalTrialEntity trial) {
        trials.put(trial.getId(), copyTrial(trial));
    }

    @Override
    public synchronized Optional<EvalTrialEntity> findTrial(String id) {
        EvalTrialEntity e = trials.get(id);
        return e == null ? Optional.empty() : Optional.of(copyTrial(e));
    }

    @Override
    public synchronized Optional<EvalTrialEntity> findTrialByKey(String runId, String caseId, int epoch) {
        String id = trialKeys.get(runId + "|" + caseId + "|" + epoch);
        return id == null ? Optional.empty() : Optional.of(copyTrial(trials.get(id)));
    }

    @Override
    public synchronized List<EvalTrialEntity> listTrials(String runId) {
        return trials.values().stream()
                .filter(t -> runId != null && runId.equals(t.getRunId()))
                .map(this::copyTrial)
                .sorted(Comparator.comparing(EvalTrialEntity::getCaseId)
                        .thenComparing(EvalTrialEntity::getEpoch))
                .toList();
    }

    @Override
    public synchronized List<EvalTrialEntity> listTrialsBySuiteId(String suiteId) {
        if (suiteId == null || suiteId.isBlank()) {
            return List.of();
        }
        return trials.values().stream()
                .filter(t -> {
                    EvalRunEntity run = runs.get(t.getRunId());
                    return run != null && suiteId.equals(run.getSuiteId());
                })
                .map(this::copyTrial)
                .sorted(Comparator.comparing(EvalTrialEntity::getRunId,
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(EvalTrialEntity::getCaseId,
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(EvalTrialEntity::getEpoch,
                                Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    @Override
    public synchronized List<EvalTrialEntity> listTrialsPaged(String runId, int limit, int offset,
                                                              String verdict, String caseId) {
        return listTrials(runId).stream()
                .filter(t -> verdict == null || verdict.isBlank() || verdict.equals(t.getVerdict()))
                .filter(t -> caseId == null || caseId.isBlank() || caseId.equals(t.getCaseId()))
                .skip(Math.max(0, offset))
                .limit(Math.max(0, limit))
                .toList();
    }

    private EvalRunEntity copyRun(EvalRunEntity e) {
        EvalRunEntity c = new EvalRunEntity();
        c.setId(e.getId());
        c.setSuiteId(e.getSuiteId());
        c.setSuiteVersion(e.getSuiteVersion());
        c.setSuiteHash(e.getSuiteHash());
        c.setName(e.getName());
        c.setNote(e.getNote());
        c.setStatus(e.getStatus());
        c.setEpochs(e.getEpochs());
        c.setPlannedTrials(e.getPlannedTrials());
        c.setPassCount(e.getPassCount());
        c.setFailCount(e.getFailCount());
        c.setErrorCount(e.getErrorCount());
        c.setLimitCount(e.getLimitCount());
        c.setUnscoredCount(e.getUnscoredCount());
        c.setCancelledCount(e.getCancelledCount());
        c.setExcludedCount(e.getExcludedCount());
        c.setZeroedCount(e.getZeroedCount());
        c.setMetricsJson(e.getMetricsJson());
        c.setSlicesJson(e.getSlicesJson());
        c.setGateJson(e.getGateJson());
        c.setManifestJson(e.getManifestJson());
        c.setBaselineRunId(e.getBaselineRunId());
        c.setExperimentId(e.getExperimentId());
        c.setExperimentName(e.getExperimentName());
        c.setVariantName(e.getVariantName());
        c.setCreatedBy(e.getCreatedBy());
        c.setErrorMessage(e.getErrorMessage());
        c.setStartedAt(e.getStartedAt());
        c.setFinishedAt(e.getFinishedAt());
        c.setCreatedAt(e.getCreatedAt());
        return c;
    }

    private EvalTrialEntity copyTrial(EvalTrialEntity e) {
        EvalTrialEntity c = new EvalTrialEntity();
        c.setId(e.getId());
        c.setRunId(e.getRunId());
        c.setCaseId(e.getCaseId());
        c.setCaseVersion(e.getCaseVersion());
        c.setEpoch(e.getEpoch());
        c.setVerdict(e.getVerdict());
        c.setTraceId(e.getTraceId());
        c.setSessionId(e.getSessionId());
        c.setResolvedQuery(e.getResolvedQuery());
        c.setFinalOutput(e.getFinalOutput());
        c.setEvidenceJson(e.getEvidenceJson());
        c.setScoresJson(e.getScoresJson());
        c.setDurationMs(e.getDurationMs());
        c.setInputTokens(e.getInputTokens());
        c.setOutputTokens(e.getOutputTokens());
        c.setCost(e.getCost());
        c.setErrorMessage(e.getErrorMessage());
        c.setRetryCount(e.getRetryCount());
        c.setStartedAt(e.getStartedAt());
        c.setFinishedAt(e.getFinishedAt());
        c.setCreatedAt(e.getCreatedAt());
        return c;
    }
}
