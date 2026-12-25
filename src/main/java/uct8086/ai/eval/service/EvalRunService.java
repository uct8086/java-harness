package uct8086.ai.eval.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.api.EvalApiModels;
import uct8086.ai.eval.api.EvalApiModels.RunDetail;
import uct8086.ai.eval.api.EvalApiModels.RunSummary;
import uct8086.ai.eval.api.EvalApiModels.ScoreSummary;
import uct8086.ai.eval.api.EvalApiModels.SuiteDetail;
import uct8086.ai.eval.api.EvalApiModels.SuiteSummary;
import uct8086.ai.eval.api.EvalApiModels.TrialDetail;
import uct8086.ai.eval.api.EvalApiModels.TrialSummary;
import uct8086.ai.eval.dsl.SuiteRegistry;
import uct8086.ai.eval.grader.EvalGrader;
import uct8086.ai.eval.grader.LlmJudgeGrader;
import uct8086.ai.eval.grader.TrialScorer;
import uct8086.ai.eval.model.BaselineComparison;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalRunRequest;
import uct8086.ai.eval.model.EvalSuite;
import uct8086.ai.eval.model.GateConfig;
import uct8086.ai.eval.model.GateConfigPatch;
import uct8086.ai.eval.model.GateResult;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.GraderVerdict;
import uct8086.ai.eval.model.RunCounts;
import uct8086.ai.eval.model.RunManifest;
import uct8086.ai.eval.model.RunMetrics;
import uct8086.ai.eval.model.RunStatus;
import uct8086.ai.eval.model.TrialEvidence;
import uct8086.ai.eval.model.TrialRecord;
import uct8086.ai.eval.model.Verdict;
import uct8086.ai.eval.persistence.EvalRunEntity;
import uct8086.ai.eval.persistence.EvalTrialEntity;
import uct8086.ai.eval.runner.TrialRunner;
import uct8086.ai.eval.stats.BaselineComparator;
import uct8086.ai.eval.stats.GateEvaluator;
import uct8086.ai.eval.stats.StatsCalculator;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Orchestrates evaluation runs: suite validation, Run Manifest, async execution with
 * idempotent (run, case, epoch) keys, cancellation/resume, offline rescoring, metrics /
 * slices / gate / baseline comparison and the REST-facing read model.
 */
@Service
public class EvalRunService {

    private static final Logger log = LoggerFactory.getLogger(EvalRunService.class);
    private static final TypeReference<List<GraderResult>> SCORES_TYPE = new TypeReference<>() {};

    private final EvalStore store;
    private final SuiteRegistry suiteRegistry;
    private final TrialRunner trialRunner;
    private final RunManifestBuilder manifestBuilder;
    private final HarnessProperties properties;
    private final ObjectMapper objectMapper;
    private final EvalAccessService evalAccessService;
    private final Executor runExecutor;
    private final ExecutorService ownedExecutor;

    private final ConcurrentHashMap<String, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> cancelReasons = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> runLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> runGenerations = new ConcurrentHashMap<>();
    private final LinkedHashSet<String> activeRuns = new LinkedHashSet<>();
    private final AtomicLong generationSeq = new AtomicLong();

    @Autowired
    public EvalRunService(EvalStore store,
                          SuiteRegistry suiteRegistry,
                          TrialRunner trialRunner,
                          RunManifestBuilder manifestBuilder,
                          HarnessProperties properties,
                          ObjectMapper objectMapper,
                          EvalAccessService evalAccessService) {
        this(store, suiteRegistry, trialRunner, manifestBuilder, properties, objectMapper,
                Executors.newVirtualThreadPerTaskExecutor(), true, evalAccessService);
    }

    /** Spring-less constructor without eval-user resolution (legacy). */
    public EvalRunService(EvalStore store,
                          SuiteRegistry suiteRegistry,
                          TrialRunner trialRunner,
                          RunManifestBuilder manifestBuilder,
                          HarnessProperties properties,
                          ObjectMapper objectMapper) {
        this(store, suiteRegistry, trialRunner, manifestBuilder, properties, objectMapper,
                Executors.newVirtualThreadPerTaskExecutor(), true, null);
    }

    /** Constructor for tests (inject a direct/synchronous or custom executor). */
    public EvalRunService(EvalStore store,
                          SuiteRegistry suiteRegistry,
                          TrialRunner trialRunner,
                          RunManifestBuilder manifestBuilder,
                          HarnessProperties properties,
                          ObjectMapper objectMapper,
                          Executor runExecutor) {
        this(store, suiteRegistry, trialRunner, manifestBuilder, properties, objectMapper,
                runExecutor, false, null);
    }

    /** Constructor for tests that also exercise eval-user resolution. */
    public EvalRunService(EvalStore store,
                          SuiteRegistry suiteRegistry,
                          TrialRunner trialRunner,
                          RunManifestBuilder manifestBuilder,
                          HarnessProperties properties,
                          ObjectMapper objectMapper,
                          EvalAccessService evalAccessService,
                          Executor runExecutor) {
        this(store, suiteRegistry, trialRunner, manifestBuilder, properties, objectMapper,
                runExecutor, false, evalAccessService);
    }

    private EvalRunService(EvalStore store, SuiteRegistry suiteRegistry, TrialRunner trialRunner,
                           RunManifestBuilder manifestBuilder, HarnessProperties properties,
                           ObjectMapper objectMapper, Executor runExecutor, boolean owned,
                           EvalAccessService evalAccessService) {
        this.store = store;
        this.suiteRegistry = suiteRegistry;
        this.trialRunner = trialRunner;
        this.manifestBuilder = manifestBuilder;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.evalAccessService = evalAccessService;
        this.runExecutor = runExecutor;
        this.ownedExecutor = owned && runExecutor instanceof ExecutorService es ? es : null;
    }

    @PreDestroy
    public void shutdown() {
        if (ownedExecutor != null) {
            ownedExecutor.shutdownNow();
        }
    }

    // ========== Suites ==========

    public List<SuiteSummary> listSuites() {
        List<SuiteSummary> out = new ArrayList<>();
        for (EvalSuite suite : suiteRegistry.list()) {
            LinkedHashSet<String> categories = new LinkedHashSet<>();
            LinkedHashSet<String> risks = new LinkedHashSet<>();
            for (EvalCase c : suite.cases()) {
                if (c.category() != null && !c.category().isBlank()) {
                    categories.add(c.category());
                }
                if (c.risk() != null && !c.risk().isBlank()) {
                    risks.add(c.risk());
                }
            }
            out.add(new SuiteSummary(suite.id(), suite.name(), suite.version(), suite.description(),
                    suite.cases().size(), List.copyOf(categories), List.copyOf(risks),
                    suite.hash(), suite.valid(), suite.errors(), suite.source(),
                    suite.customCaseCount(), suite.customCaseIds()));
        }
        return out;
    }

    public SuiteDetail getSuite(String id) {
        return SuiteDetail.from(suiteRegistry.require(id));
    }

    // ========== Start run ==========

    public RunSummary startRun(EvalRunRequest request, Long createdBy) {
        if (!properties.getEval().isEnabled()) {
            throw new EvalError.Validation("evaluation is disabled (uct8086.ai.eval.enabled=false)");
        }
        if (request == null || request.suiteId() == null || request.suiteId().isBlank()) {
            throw new EvalError.Validation("suiteId is required");
        }
        EvalSuite suite = suiteRegistry.require(request.suiteId());
        if (!suite.valid()) {
            throw new EvalError.Validation("suite '" + suite.id() + "' is invalid: "
                    + String.join("; ", suite.errors()));
        }
        int epochs = request.epochs() != null ? request.epochs()
                : properties.getEval().getDefaultEpochs();
        int maxEpochs = Math.max(1, properties.getEval().getMaxEpochs());
        if (epochs < 1 || epochs > maxEpochs) {
            throw new EvalError.Validation("epochs must be between 1 and " + maxEpochs);
        }
        GateConfigPatch overrides = request.gateOverrides() == null
                ? GateConfigPatch.empty() : request.gateOverrides();
        try {
            overrides.validate();
            suite.gate().validate();
        } catch (IllegalArgumentException e) {
            throw new EvalError.Validation(e.getMessage());
        }
        GateConfig gate = overrides.apply(suite.gate().apply(properties.getEval().defaultGateConfig()));
        List<EvalCase> cases = selectCases(suite, request.caseIds());
        if (cases.isEmpty()) {
            throw new EvalError.Validation("no valid case selected");
        }
        if (request.baselineRunId() != null && !request.baselineRunId().isBlank()) {
            EvalRunEntity baseline = store.findRun(request.baselineRunId())
                    .orElseThrow(() -> new EvalError.NotFound("baseline run not found: " + request.baselineRunId()));
            if (!Objects.equals(baseline.getSuiteId(), suite.id())) {
                throw new EvalError.Validation("baseline run belongs to a different suite");
            }
        }
        int planned = cases.size() * epochs;
        Instant started = Instant.now();
        Long evalUserId = resolveEvalUserId(createdBy);
        String manifestJson = writeJson(manifestBuilder.build(suite, cases, epochs, planned, gate,
                createdBy, evalUserId, started, trialRunner.graderDescriptors()));

        EvalRunEntity run = new EvalRunEntity();
        run.setId(UUID.randomUUID().toString());
        run.setSuiteId(suite.id());
        run.setSuiteVersion(suite.version());
        run.setSuiteHash(suite.hash());
        run.setName(request.name() == null || request.name().isBlank()
                ? suite.name() + " run" : request.name().trim());
        run.setNote(request.note());
        run.setStatus(RunStatus.PENDING.name());
        run.setEpochs(epochs);
        run.setPlannedTrials(planned);
        run.setPassCount(0);
        run.setFailCount(0);
        run.setErrorCount(0);
        run.setLimitCount(0);
        run.setUnscoredCount(0);
        run.setCancelledCount(0);
        run.setExcludedCount(0);
        run.setZeroedCount(0);
        run.setManifestJson(manifestJson);
        run.setBaselineRunId(request.baselineRunId());
        run.setCreatedBy(createdBy);
        run.setCreatedAt(LocalDateTime.now());
        store.insertRun(run);
        cancelFlags.put(run.getId(), new AtomicBoolean(false));
        submitExecution(run.getId(), cases, epochs, gate, createdBy, evalUserId);
        return toSummary(store.findRun(run.getId()).orElse(run));
    }

    private Long resolveEvalUserId(Long callerUserId) {
        return evalAccessService != null
                ? evalAccessService.resolveEvalUserId(callerUserId)
                : callerUserId;
    }

    private List<EvalCase> selectCases(EvalSuite suite, List<String> requestedIds) {
        if (requestedIds == null || requestedIds.isEmpty()) {
            return suite.cases();
        }
        Map<String, EvalCase> byId = new LinkedHashMap<>();
        for (EvalCase c : suite.cases()) {
            byId.put(c.id(), c);
        }
        List<String> unknown = requestedIds.stream()
                .filter(id -> id == null || !byId.containsKey(id))
                .map(String::valueOf).toList();
        if (!unknown.isEmpty()) {
            throw new EvalError.Validation("unknown caseId(s) in suite '" + suite.id() + "': "
                    + String.join(", ", unknown));
        }
        LinkedHashSet<String> wanted = new LinkedHashSet<>(requestedIds);
        List<EvalCase> out = new ArrayList<>();
        for (EvalCase c : suite.cases()) {
            if (wanted.contains(c.id())) {
                out.add(c);
            }
        }
        return out;
    }

    private void submitExecution(String runId, List<EvalCase> cases, int epochs,
                                 GateConfig gate, Long createdBy, Long evalUserId) {
        long generation = generationSeq.incrementAndGet();
        runGenerations.put(runId, generation);
        try {
            runExecutor.execute(() -> executeRun(runId, generation, cases, epochs, gate,
                    createdBy, evalUserId));
        } catch (RejectedExecutionException e) {
            markFailed(runId, "execution rejected: " + e.getMessage());
        }
    }

    private void executeRun(String runId, long generation, List<EvalCase> cases,
                            int epochs, GateConfig gate, Long createdBy, Long evalUserId) {
        if (!activeRuns.add(runId)) {
            log.warn("[EVAL] duplicate execution attempt ignored for run {}", runId);
            return;
        }
        try {
            if (!isCurrentGeneration(runId, generation)) {
                return;
            }
            EvalRunEntity run = store.findRun(runId)
                    .orElseThrow(() -> new IllegalStateException("run disappeared: " + runId));
            synchronized (runLock(runId)) {
                EvalRunEntity fresh = store.findRun(runId).orElse(run);
                if (!isCancelled(runId) && !RunStatus.CANCELLED.name().equals(fresh.getStatus())) {
                    fresh.setStatus(RunStatus.RUNNING.name());
                    if (fresh.getStartedAt() == null) {
                        fresh.setStartedAt(LocalDateTime.now());
                    }
                    fresh.setErrorMessage(null);
                    store.updateRun(fresh);
                }
            }

            List<PlannedTrial> planned = new ArrayList<>();
            for (EvalCase c : cases) {
                for (int e = 1; e <= epochs; e++) {
                    planned.add(new PlannedTrial(c, e));
                }
            }
            boolean aborted = false;
            for (int i = 0; i < planned.size(); i++) {
                if (!isCurrentGeneration(runId, generation)) {
                    return;
                }
                if (isCancelled(runId) || isRunCancelledInDb(runId)) {
                    aborted = true;
                    String reason = cancelReasons.getOrDefault(runId, "run cancelled by operator");
                    for (int j = i; j < planned.size(); j++) {
                        ensureCancelledTrial(runId, planned.get(j), reason,
                                evalUserId != null ? evalUserId : createdBy);
                    }
                    break;
                }
                PlannedTrial p = planned.get(i);
                Optional<EvalTrialEntity> existing = store.findTrialByKey(runId, p.caseDef().id(), p.epoch());
                if (existing.isPresent() && !Verdict.CANCELLED.name().equals(existing.get().getVerdict())) {
                    continue; // idempotent reuse of existing completed trial
                }
                long timeoutMs = resolveTimeoutMs(p.caseDef());
                String trialId = existing.map(EvalTrialEntity::getId)
                        .orElse(UUID.randomUUID().toString());
                TrialRecord record = trialRunner.runTrial(runId, p.caseDef(), p.epoch(),
                        evalUserId != null ? evalUserId : createdBy, timeoutMs, Instant.now(), trialId);
                EvalTrialEntity entity = toTrialEntity(record);
                if (existing.isPresent()) {
                    entity.setCreatedAt(existing.get().getCreatedAt() == null
                            ? LocalDateTime.now() : existing.get().getCreatedAt());
                    store.updateTrial(entity);
                } else {
                    store.insertTrial(entity);
                }
            }

            if (!isCurrentGeneration(runId, generation)) {
                return;
            }
            EvalRunEntity fresh = store.findRun(runId)
                    .orElseThrow(() -> new IllegalStateException("run disappeared: " + runId));
            boolean finalCancelled = isCancelled(runId) || aborted
                    || RunStatus.CANCELLED.name().equals(fresh.getStatus());
            List<TrialRecord> records = store.listTrials(runId).stream().map(this::toTrialRecord).toList();
            int plannedCount = fresh.getPlannedTrials() != null
                    ? fresh.getPlannedTrials() : planned.size();
            StatsCalculator calc = new StatsCalculator(properties.getEval().getBootstrapSamples(),
                    properties.getEval().getBootstrapSeed());
            RunMetrics metrics = calc.compute(records, plannedCount, gate);
            GateResult gateResult = GateEvaluator.evaluate(metrics, records, gate);
            synchronized (runLock(runId)) {
                EvalRunEntity latest = store.findRun(runId).orElse(fresh);
                boolean cancelledNow = finalCancelled || isCancelled(runId)
                        || RunStatus.CANCELLED.name().equals(latest.getStatus());
                latest.setStatus(cancelledNow ? RunStatus.CANCELLED.name() : RunStatus.COMPLETED.name());
                applyMetrics(latest, metrics, gateResult);
                latest.setFinishedAt(LocalDateTime.now());
                latest.setErrorMessage(cancelledNow
                        ? cancelReasons.getOrDefault(runId, "cancelled") : null);
                store.updateRun(latest);
            }
        } catch (Throwable e) {
            log.error("[EVAL] run {} failed", runId, e);
            markFailed(runId, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            activeRuns.remove(runId);
        }
    }

    private record PlannedTrial(EvalCase caseDef, int epoch) {
    }

    private long resolveTimeoutMs(EvalCase caseDef) {
        long global = properties.getEval().getTrialTimeoutMs();
        if (global <= 0) {
            global = 180000L;
        }
        Long caseMax = caseDef.assertions().maxDurationMs();
        long effective = caseMax != null && caseMax > 0 ? Math.min(global, caseMax) : global;
        return Math.max(1L, effective);
    }

    private void ensureCancelledTrial(String runId, PlannedTrial p, String reason, Long createdBy) {
        Optional<EvalTrialEntity> existing = store.findTrialByKey(runId, p.caseDef().id(), p.epoch());
        if (existing.isPresent()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        EvalTrialEntity entity = new EvalTrialEntity();
        entity.setId(UUID.randomUUID().toString());
        entity.setRunId(runId);
        entity.setCaseId(p.caseDef().id());
        entity.setCaseVersion(p.caseDef().version());
        entity.setEpoch(p.epoch());
        entity.setVerdict(Verdict.CANCELLED.name());
        entity.setFinalOutput(null);
        TrialEvidence evidence = new TrialEvidence(
                p.caseDef().id(), p.caseDef().version(), p.epoch(), null, createdBy, p.caseDef(),
                List.of(), List.of(), null, 0, 0, 0, 0, 0.0, List.of(), List.of(), null);
        entity.setEvidenceJson(writeJson(evidence));
        entity.setScoresJson("[]");
        entity.setDurationMs(0L);
        entity.setInputTokens(0L);
        entity.setOutputTokens(0L);
        entity.setCost(0.0);
        entity.setErrorMessage(reason);
        entity.setRetryCount(0);
        entity.setStartedAt(now);
        entity.setFinishedAt(now);
        entity.setCreatedAt(now);
        store.insertTrial(entity);
    }

    // ========== Read model ==========

    public List<RunSummary> listRuns(int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        return store.listRuns(safeLimit, safeOffset).stream().map(this::toSummary).toList();
    }

    public RunDetail getRunDetail(String runId, String baselineId) {
        EvalRunEntity run = requireRun(runId);
        RunSummary summary = toSummary(run);
        RunManifest manifest = parseManifest(run.getManifestJson());
        RunMetrics metrics = parseMetrics(run.getMetricsJson());
        GateResult gate = parseGate(run.getGateJson());
        BaselineComparison comparison = null;
        if (metrics != null) {
            String effectiveBaselineId = baselineId;
            if ((effectiveBaselineId == null || effectiveBaselineId.isBlank())
                    && run.getBaselineRunId() != null && !run.getBaselineRunId().isBlank()) {
                effectiveBaselineId = run.getBaselineRunId();
            }
            if (effectiveBaselineId != null && !effectiveBaselineId.isBlank()) {
                EvalRunEntity baseline = requireRun(effectiveBaselineId);
                if (!Objects.equals(baseline.getSuiteId(), run.getSuiteId())) {
                    throw new EvalError.Validation("baseline run belongs to a different suite");
                }
                RunMetrics baselineMetrics = parseMetrics(baseline.getMetricsJson());
                if (baselineMetrics == null) {
                    throw new EvalError.Validation("baseline run has no metrics (status="
                            + baseline.getStatus() + ")");
                }
                comparison = BaselineComparator.compare(baseline.getId(), baseline.getSuiteId(),
                        metrics, baselineMetrics);
            } else if (properties.getEval().isAutoBaseline() && run.getCreatedAt() != null) {
                Optional<EvalRunEntity> baseline = store.findLatestCompletedBaseline(
                        run.getSuiteId(), run.getId(), run.getCreatedAt());
                if (baseline.isPresent()) {
                    RunMetrics baselineMetrics = parseMetrics(baseline.get().getMetricsJson());
                    if (baselineMetrics != null) {
                        comparison = BaselineComparator.compare(baseline.get().getId(),
                                baseline.get().getSuiteId(), metrics, baselineMetrics);
                    }
                }
            }
        }
        return new RunDetail(summary, manifest, metrics,
                metrics == null ? List.of() : metrics.slices(), gate, comparison);
    }

    public List<TrialSummary> listTrials(String runId, int limit, int offset,
                                         String verdict, String caseId) {
        requireRun(runId);
        String normalizedVerdict = null;
        if (verdict != null && !verdict.isBlank()) {
            try {
                normalizedVerdict = Verdict.valueOf(verdict.trim().toUpperCase(java.util.Locale.ROOT)).name();
            } catch (IllegalArgumentException e) {
                throw new EvalError.Validation("invalid verdict filter: " + verdict);
            }
        }
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        return store.listTrialsPaged(runId, safeLimit, safeOffset, normalizedVerdict, caseId)
                .stream().map(this::toTrialSummary).toList();
    }

    public TrialDetail getTrial(String trialId) {
        EvalTrialEntity entity = store.findTrial(trialId)
                .orElseThrow(() -> new EvalError.NotFound("trial not found: " + trialId));
        List<GraderResult> scores = parseScores(entity.getScoresJson());
        TrialEvidence evidence = parseEvidence(entity.getEvidenceJson());
        List<String> traceIds = evidence != null && !evidence.traceIds().isEmpty()
                ? evidence.traceIds()
                : (entity.getTraceId() == null ? List.of() : List.of(entity.getTraceId()));
        long input = nvl(entity.getInputTokens());
        long output = nvl(entity.getOutputTokens());
        return new TrialDetail(entity.getId(), entity.getRunId(), entity.getCaseId(),
                nvl(entity.getCaseVersion()), nvl(entity.getEpoch()), entity.getVerdict(),
                scores, evidence, traceIds, entity.getSessionId(), entity.getResolvedQuery(),
                entity.getFinalOutput(), input, output, input + output, nvl(entity.getCost()),
                nvl(entity.getDurationMs()), entity.getErrorMessage(),
                toInstant(entity.getStartedAt()), toInstant(entity.getFinishedAt()),
                nvl(entity.getRetryCount()), toInstant(entity.getCreatedAt()));
    }

    // ========== Cancel / Resume / Rescore ==========

    public RunSummary cancelRun(String runId, String reason, Long userId) {
        EvalRunEntity run = requireRun(runId);
        synchronized (runLock(runId)) {
            run = requireRun(runId);
            if (!RunStatus.PENDING.name().equals(run.getStatus())
                    && !RunStatus.RUNNING.name().equals(run.getStatus())) {
                throw new EvalError.Conflict("run cannot be cancelled in status " + run.getStatus());
            }
            String text = "cancelled by user " + userId
                    + (reason != null && !reason.isBlank() ? ": " + reason.trim() : "");
            cancelReasons.put(runId, text);
            cancelFlags.computeIfAbsent(runId, k -> new AtomicBoolean(false)).set(true);
            run.setStatus(RunStatus.CANCELLED.name());
            run.setErrorMessage(text);
            store.updateRun(run);
        }
        return toSummary(store.findRun(runId).orElse(run));
    }

    public RunSummary resumeRun(String runId, Long userId) {
        EvalRunEntity run = requireRun(runId);
        if (RunStatus.PENDING.name().equals(run.getStatus())
                || RunStatus.RUNNING.name().equals(run.getStatus())) {
            throw new EvalError.Conflict("run is still active: " + run.getStatus());
        }
        if (RunStatus.COMPLETED.name().equals(run.getStatus())) {
            throw new EvalError.Conflict("run is already COMPLETED");
        }
        if (activeRuns.contains(runId)) {
            throw new EvalError.Conflict("run execution is still active");
        }
        RunManifest manifest = parseManifest(run.getManifestJson());
        if (manifest == null) {
            throw new EvalError.Validation("run has no manifest; cannot resume");
        }
        EvalSuite suite = suiteRegistry.find(run.getSuiteId())
                .orElseThrow(() -> new EvalError.Validation("cannot resume: suite not found: "
                        + run.getSuiteId()));
        if (!suite.valid()) {
            throw new EvalError.Validation("cannot resume: suite '" + suite.id() + "' is invalid");
        }
        if (manifest.suiteHash() != null && suite.hash() != null
                && !manifest.suiteHash().equals(suite.hash())) {
            throw new EvalError.Validation("cannot resume: suite content changed since run start "
                    + "(hash mismatch); start a new run instead");
        }
        List<String> ids = manifest.caseIds();
        List<EvalCase> cases;
        if (ids == null || ids.isEmpty()) {
            cases = suite.cases();
        } else {
            Map<String, EvalCase> byId = new LinkedHashMap<>();
            for (EvalCase c : suite.cases()) {
                byId.put(c.id(), c);
            }
            cases = new ArrayList<>();
            for (String id : ids) {
                EvalCase c = byId.get(id);
                if (c == null) {
                    throw new EvalError.Validation("cannot resume: case '" + id
                            + "' not found in current suite");
                }
                cases.add(c);
            }
        }
        if (cases.isEmpty()) {
            throw new EvalError.Validation("cannot resume: no case selected");
        }
        int epochs = run.getEpochs() != null && run.getEpochs() > 0
                ? run.getEpochs() : manifest.epochs();
        GateConfig gate = manifest.gate() != null
                ? manifest.gate() : properties.getEval().defaultGateConfig();
        cancelFlags.put(runId, new AtomicBoolean(false));
        cancelReasons.remove(runId);
        synchronized (runLock(runId)) {
            EvalRunEntity latest = requireRun(runId);
            latest.setStatus(RunStatus.RUNNING.name());
            latest.setErrorMessage(null);
            latest.setFinishedAt(null);
            store.updateRun(latest);
        }
        Long evalUserId = manifest.evalUserId() != null
                ? manifest.evalUserId() : resolveEvalUserId(run.getCreatedBy());
        submitExecution(runId, cases, epochs, gate, run.getCreatedBy(), evalUserId);
        return toSummary(store.findRun(runId).orElse(run));
    }

    public RunDetail rescoreRun(String runId) {
        if (!properties.getEval().isEnabled()) {
            throw new EvalError.Validation("evaluation is disabled (uct8086.ai.eval.enabled=false)");
        }
        EvalRunEntity run = requireRun(runId);
        if (!RunStatus.COMPLETED.name().equals(run.getStatus())
                && !RunStatus.FAILED.name().equals(run.getStatus())) {
            throw new EvalError.Conflict("run cannot be rescored in status " + run.getStatus());
        }
        RunManifest manifest = parseManifest(run.getManifestJson());
        GateConfig gate = manifest != null && manifest.gate() != null
                ? manifest.gate() : properties.getEval().defaultGateConfig();
        List<EvalTrialEntity> rows = store.listTrials(runId);
        List<TrialRecord> records = new ArrayList<>();
        for (EvalTrialEntity row : rows) {
            Verdict verdict = parseVerdict(row.getVerdict());
            if (verdict == null || verdict.isExecutionTerminal()) {
                records.add(toTrialRecord(row));
                continue;
            }
            TrialEvidence evidence = parseEvidence(row.getEvidenceJson());
            EvalCase caseDef = evidence == null ? null : evidence.evalCase();
            if (evidence == null || caseDef == null) {
                records.add(toTrialRecord(row));
                continue;
            }
            List<GraderResult> results = new ArrayList<>();
            for (EvalGrader grader : trialRunner.graders()) {
                try {
                    results.add(grader.grade(caseDef, evidence));
                } catch (Exception e) {
                    results.add(GraderResult.error(grader.name(), grader.version(), true,
                            "grader threw exception: " + e.getMessage(),
                            Map.of("exception", e.getClass().getSimpleName())));
                }
            }
            TrialScorer.ScoreOutcome outcome = TrialScorer.score(caseDef, evidence, results);
            row.setVerdict(outcome.verdict().name());
            row.setScoresJson(writeJson(outcome.scores()));
            row.setErrorMessage(outcome.reason());
            store.updateTrial(row);
            records.add(toTrialRecord(row));
        }
        int planned = run.getPlannedTrials() != null ? run.getPlannedTrials() : records.size();
        StatsCalculator calc = new StatsCalculator(properties.getEval().getBootstrapSamples(),
                properties.getEval().getBootstrapSeed());
        RunMetrics metrics = calc.compute(records, planned, gate);
        GateResult gateResult = GateEvaluator.evaluate(metrics, records, gate);
        if (manifest != null) {
            // Re-grading uses the current judge configuration; keep the manifest's judge
            // model/prompt version and config snapshot in sync with what actually rated
            // this rescore (per-trial score evidence also records the actual judge model).
            String judgeModel = manifestBuilder.resolveJudgeModel(manifest.agentModel());
            Map<String, Object> snapshot = new LinkedHashMap<>(manifest.configSnapshot());
            Object evalSnapshot = snapshot.get("eval");
            if (evalSnapshot instanceof Map<?, ?> evalMap) {
                Map<String, Object> updatedEval = new LinkedHashMap<>();
                evalMap.forEach((k, v) -> updatedEval.put(String.valueOf(k), v));
                updatedEval.put("judgeModel", judgeModel);
                updatedEval.put("judgeModelSource",
                        properties.getEval().getJudgeModel() == null
                                || properties.getEval().getJudgeModel().isBlank()
                                ? "main-model-fallback" : "configured");
                snapshot.put("eval", updatedEval);
            }
            RunManifest updated = new RunManifest(
                    manifest.suiteId(), manifest.suiteVersion(), manifest.suiteHash(),
                    manifest.caseCount(), manifest.epochs(), manifest.plannedTrials(),
                    manifest.agentModel(), manifest.temperature(), judgeModel,
                    LlmJudgeGrader.PROMPT_VERSION, manifest.appVersion(), manifest.gitCommit(),
                    manifest.javaVersion(), manifest.os(), trialRunner.graderDescriptors(),
                    manifest.caseIds(), manifest.concurrency(), manifest.trialTimeoutMs(),
                    manifest.maxTurns(), manifest.createdBy(), manifest.evalUserId(),
                    manifest.startedAt(), Instant.now(), manifest.gate(), snapshot);
            run.setManifestJson(writeJson(updated));
        }
        applyMetrics(run, metrics, gateResult);
        store.updateRun(run);
        return getRunDetail(runId, null);
    }

    private void markFailed(String runId, String message) {
        try {
            store.findRun(runId).ifPresent(r -> {
                r.setStatus(RunStatus.FAILED.name());
                r.setErrorMessage(message);
                r.setFinishedAt(LocalDateTime.now());
                store.updateRun(r);
            });
        } catch (Exception e) {
            log.warn("[EVAL] failed to mark run {} FAILED: {}", runId, e.getMessage());
        }
    }

    // ========== Mapping helpers ==========

    private EvalRunEntity requireRun(String runId) {
        return store.findRun(runId)
                .orElseThrow(() -> new EvalError.NotFound("run not found: " + runId));
    }

    private Object runLock(String runId) {
        return runLocks.computeIfAbsent(runId, k -> new Object());
    }

    private boolean isCancelled(String runId) {
        AtomicBoolean flag = cancelFlags.get(runId);
        return flag != null && flag.get();
    }

    private boolean isCurrentGeneration(String runId, long generation) {
        Long current = runGenerations.get(runId);
        return current != null && current == generation;
    }

    private boolean isRunCancelledInDb(String runId) {
        try {
            return store.findRun(runId)
                    .map(r -> RunStatus.CANCELLED.name().equals(r.getStatus()))
                    .orElse(false);
        } catch (Exception e) {
            return false;
        }
    }

    private void applyMetrics(EvalRunEntity run, RunMetrics metrics, GateResult gateResult) {
        RunCounts c = metrics.counts();
        run.setPassCount(c.pass());
        run.setFailCount(c.fail());
        run.setErrorCount(c.error());
        run.setLimitCount(c.limit());
        run.setUnscoredCount(c.unscored());
        run.setCancelledCount(c.cancelled());
        run.setExcludedCount(c.excluded());
        run.setZeroedCount(c.zeroed());
        run.setMetricsJson(writeJson(metrics));
        run.setSlicesJson(writeJson(metrics.slices()));
        run.setGateJson(writeJson(gateResult));
    }

    private EvalTrialEntity toTrialEntity(TrialRecord record) {
        EvalTrialEntity e = new EvalTrialEntity();
        e.setId(record.id());
        e.setRunId(record.runId());
        e.setCaseId(record.caseId());
        e.setCaseVersion(record.caseVersion());
        e.setEpoch(record.epoch());
        e.setVerdict(record.verdict() == null ? Verdict.ERROR.name() : record.verdict().name());
        e.setTraceId(record.traceIds().isEmpty() ? null : record.traceIds().get(0));
        e.setSessionId(record.sessionId());
        e.setResolvedQuery(record.resolvedQuery());
        e.setFinalOutput(record.finalOutput());
        e.setEvidenceJson(record.evidence() == null ? null : writeJson(record.evidence()));
        e.setScoresJson(writeJson(record.scores()));
        e.setDurationMs(record.durationMs());
        e.setInputTokens(record.inputTokens());
        e.setOutputTokens(record.outputTokens());
        e.setCost(record.cost());
        e.setErrorMessage(record.errorMessage());
        e.setRetryCount(record.retryCount());
        e.setStartedAt(toLocalDateTime(record.startedAt()));
        e.setFinishedAt(toLocalDateTime(record.finishedAt()));
        e.setCreatedAt(toLocalDateTime(record.createdAt() == null ? Instant.now() : record.createdAt()));
        return e;
    }

    private TrialRecord toTrialRecord(EvalTrialEntity e) {
        List<GraderResult> scores = parseScores(e.getScoresJson());
        TrialEvidence evidence = parseEvidence(e.getEvidenceJson());
        Verdict verdict = parseVerdict(e.getVerdict());
        if (verdict == null) {
            verdict = Verdict.ERROR;
        }
        List<String> traceIds = evidence != null && !evidence.traceIds().isEmpty()
                ? evidence.traceIds()
                : (e.getTraceId() == null ? List.of() : List.of(e.getTraceId()));
        long input = nvl(e.getInputTokens());
        long output = nvl(e.getOutputTokens());
        return new TrialRecord(
                e.getId(), e.getRunId(), e.getCaseId(), nvl(e.getCaseVersion()), nvl(e.getEpoch()),
                verdict, scores, evidence, traceIds, e.getSessionId(), e.getResolvedQuery(),
                e.getFinalOutput(), input, output, input + output, nvl(e.getCost()),
                nvl(e.getDurationMs()), e.getErrorMessage(),
                toInstant(e.getStartedAt()), toInstant(e.getFinishedAt()),
                nvl(e.getRetryCount()), toInstant(e.getCreatedAt()));
    }

    private TrialSummary toTrialSummary(EvalTrialEntity e) {
        List<GraderResult> scores = parseScores(e.getScoresJson());
        List<String> failureReasons = new ArrayList<>();
        boolean safetyViolation = false;
        List<ScoreSummary> scoreSummaries = new ArrayList<>();
        for (GraderResult s : scores) {
            safetyViolation |= s.safetyViolation();
            scoreSummaries.add(ScoreSummary.from(s));
            if (s.verdict() != GraderVerdict.PASS && s.verdict() != GraderVerdict.SKIP) {
                failureReasons.add(s.grader() + ": "
                        + (s.reason() == null ? s.verdict() : s.reason()));
            }
        }
        if (e.getErrorMessage() != null && !e.getErrorMessage().isBlank()) {
            failureReasons.add(e.getErrorMessage());
        }
        long input = nvl(e.getInputTokens());
        long output = nvl(e.getOutputTokens());
        return new TrialSummary(e.getId(), e.getRunId(), e.getCaseId(), nvl(e.getCaseVersion()),
                nvl(e.getEpoch()), e.getVerdict(), nvl(e.getDurationMs()), input, output,
                input + output, nvl(e.getCost()), e.getResolvedQuery(), e.getErrorMessage(),
                safetyViolation, List.copyOf(failureReasons), List.copyOf(scoreSummaries),
                toInstant(e.getCreatedAt()));
    }

    private RunSummary toSummary(EvalRunEntity e) {
        RunMetrics metrics = parseMetrics(e.getMetricsJson());
        GateResult gate = parseGate(e.getGateJson());
        RunCounts counts;
        if (metrics != null) {
            counts = metrics.counts();
        } else {
            int planned = nvl(e.getPlannedTrials());
            int pass = nvl(e.getPassCount());
            int fail = nvl(e.getFailCount());
            int error = nvl(e.getErrorCount());
            int limit = nvl(e.getLimitCount());
            int unscored = nvl(e.getUnscoredCount());
            int cancelled = nvl(e.getCancelledCount());
            int excluded = nvl(e.getExcludedCount());
            int zeroed = nvl(e.getZeroedCount());
            int scored = pass + fail + limit;
            double coverage = planned > 0 ? (double) scored / planned : 0.0;
            int attempted = planned - cancelled - excluded;
            counts = new RunCounts(planned, pass, fail, error, limit, unscored, cancelled,
                    excluded, zeroed, scored, coverage,
                    attempted > 0 ? (double) scored / attempted : null,
                    planned > 0 ? (double) (planned - error - cancelled - excluded) / planned : 0.0);
        }
        return new RunSummary(e.getId(), e.getSuiteId(), nvl(e.getSuiteVersion()), e.getSuiteHash(),
                e.getName(), e.getNote(), e.getStatus(), nvl(e.getEpochs()),
                nvl(e.getPlannedTrials()), e.getCreatedBy(), e.getBaselineRunId(),
                e.getErrorMessage(), counts,
                metrics == null ? null : metrics.passAt1(),
                counts.coverage(),
                gate == null ? null : gate.passed(),
                toInstant(e.getCreatedAt()), toInstant(e.getStartedAt()),
                toInstant(e.getFinishedAt()));
    }

    private RunManifest parseManifest(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, RunManifest.class);
        } catch (Exception e) {
            log.warn("[EVAL] failed to parse manifest: {}", e.getMessage());
            return null;
        }
    }

    private RunMetrics parseMetrics(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, RunMetrics.class);
        } catch (Exception e) {
            log.warn("[EVAL] failed to parse metrics: {}", e.getMessage());
            return null;
        }
    }

    private GateResult parseGate(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, GateResult.class);
        } catch (Exception e) {
            log.warn("[EVAL] failed to parse gate: {}", e.getMessage());
            return null;
        }
    }

    private List<GraderResult> parseScores(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<GraderResult> parsed = objectMapper.readValue(json, SCORES_TYPE);
            return parsed == null ? List.of() : parsed;
        } catch (Exception e) {
            log.warn("[EVAL] failed to parse scores: {}", e.getMessage());
            return List.of();
        }
    }

    private TrialEvidence parseEvidence(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, TrialEvidence.class);
        } catch (Exception e) {
            log.warn("[EVAL] failed to parse evidence: {}", e.getMessage());
            return null;
        }
    }

    private Verdict parseVerdict(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        try {
            return Verdict.valueOf(name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("failed to serialize eval payload: " + e.getMessage(), e);
        }
    }

    private static Instant toInstant(LocalDateTime ldt) {
        return ldt == null ? null : ldt.atZone(ZoneId.systemDefault()).toInstant();
    }

    private static LocalDateTime toLocalDateTime(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
    }

    private static int nvl(Integer v) {
        return v == null ? 0 : v;
    }

    private static long nvl(Long v) {
        return v == null ? 0L : v;
    }

    private static double nvl(Double v) {
        return v == null ? 0.0 : v;
    }
}
