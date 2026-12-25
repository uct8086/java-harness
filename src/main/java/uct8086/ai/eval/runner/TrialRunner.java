package uct8086.ai.eval.runner;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import uct8086.ai.eval.grader.EvalGrader;
import uct8086.ai.eval.grader.TrialScorer;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalFixture;
import uct8086.ai.eval.model.EvalRunOverrides;
import uct8086.ai.eval.model.FixtureEvidence;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.OutcomeEvidence;
import uct8086.ai.eval.model.TrialEvidence;
import uct8086.ai.eval.model.TrialRecord;
import uct8086.ai.eval.model.Verdict;
import uct8086.ai.eval.service.EvalAccessService;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Executes one trial with a hard timeout on a virtual thread, builds the immutable
 * evidence snapshot, grades it and returns a {@link TrialRecord}. Solver exceptions map
 * to ERROR, hard timeouts map to LIMIT (never silently dropped).
 *
 * <p>P1 environment orchestration around the solver (in order):
 * <ol>
 *   <li>resolve the dedicated eval user via {@link EvalAccessService#resolveEvalUserId};</li>
 *   <li>create an independent workspace sandbox ({@link TrialWorkspaceManager});</li>
 *   <li>seed the effective case fixture ({@link EvalFixtureService}) — any seed failure
 *       produces trial ERROR {@code fixture_seed_failed: ...};</li>
 *   <li>run the solver with the sandbox path in {@link TrialContext#workspace()};</li>
 *   <li>collect Outcome evidence ({@link OutcomeCollector}) when the case declares
 *       {@code assertions.outcome};</li>
 *   <li>in {@code finally}: best-effort fixture cleanup + sandbox deletion so cleanup
 *       happens on normal/error/timeout paths alike.</li>
 * </ol>
 */
@Component
public class TrialRunner {

    private static final Logger log = LoggerFactory.getLogger(TrialRunner.class);

    private final EvalSolver solver;
    private final List<EvalGrader> graders;
    private final EvalAccessService accessService;
    private final EvalFixtureService fixtureService;
    private final TrialWorkspaceManager workspaceManager;
    private final OutcomeCollector outcomeCollector;

    @Autowired
    public TrialRunner(EvalSolver solver, List<EvalGrader> graders,
                       EvalAccessService accessService,
                       EvalFixtureService fixtureService,
                       TrialWorkspaceManager workspaceManager,
                       OutcomeCollector outcomeCollector) {
        this.solver = solver;
        this.graders = graders == null ? List.of() : List.copyOf(graders);
        this.accessService = accessService;
        this.fixtureService = fixtureService;
        this.workspaceManager = workspaceManager;
        this.outcomeCollector = outcomeCollector;
    }

    /** Legacy/lightweight constructor (no fixture, sandbox, outcome or eval-user resolution). */
    public TrialRunner(EvalSolver solver, List<EvalGrader> graders) {
        this(solver, graders, null, null, null, null);
    }

    public List<EvalGrader> graders() {
        return graders;
    }

    public List<uct8086.ai.eval.model.GraderDescriptor> graderDescriptors() {
        return graders.stream()
                .map(g -> new uct8086.ai.eval.model.GraderDescriptor(g.name(), g.version()))
                .toList();
    }

    public TrialRecord runTrial(String runId, EvalCase caseDef, int epoch, Long userId,
                                long timeoutMs, Instant createdAt) {
        return runTrial(runId, caseDef, epoch, userId, timeoutMs, createdAt, UUID.randomUUID().toString());
    }

    public TrialRecord runTrial(String runId, EvalCase caseDef, int epoch, Long userId,
                                long timeoutMs, Instant createdAt, String trialId) {
        return runTrial(runId, caseDef, epoch, userId, timeoutMs, createdAt, trialId,
                EvalRunOverrides.empty());
    }

    public TrialRecord runTrial(String runId, EvalCase caseDef, int epoch, Long userId,
                                long timeoutMs, Instant createdAt, String trialId,
                                EvalRunOverrides overrides) {
        EvalRunOverrides effectiveOverrides = overrides == null
                ? EvalRunOverrides.empty() : overrides;
        Instant startedAt = Instant.now();
        Long effectiveUserId = accessService != null
                ? accessService.resolveEvalUserId(userId) : userId;
        List<TrialEvidence.TurnEvidence> sink = Collections.synchronizedList(new ArrayList<>());
        EvalFixture fixture = caseDef.fixture() == null ? EvalFixture.empty() : caseDef.fixture();
        boolean hasFixture = !fixture.isEmpty();
        Path workspace = null;
        EvalFixtureService.SeedOutcome seed = EvalFixtureService.SeedOutcome.empty();
        EvalFixtureService.CleanupOutcome cleanup = new EvalFixtureService.CleanupOutcome(true, List.of());
        OutcomeEvidence outcomeEvidence = null;
        boolean seedFailed = false;
        String seedError = null;
        TrialExecution execution;
        long startNanos = System.nanoTime();

        try {
            if (workspaceManager != null) {
                try {
                    workspace = workspaceManager.create(runId, caseDef.id(), epoch);
                } catch (Exception e) {
                    seedFailed = true;
                    seedError = "workspace_create_failed: " + message(e);
                }
            }
            if (!seedFailed && hasFixture) {
                if (fixtureService == null) {
                    seedFailed = true;
                    seedError = "fixture_seed_failed: fixture service unavailable";
                } else {
                    seed = fixtureService.seed(effectiveUserId, fixture, workspace);
                    if (!seed.ok()) {
                        seedFailed = true;
                        seedError = "fixture_seed_failed: " + seed.error();
                    }
                }
            }
            if (seedFailed) {
                execution = TrialExecution.error(seedError, List.of(), null, List.of(),
                        elapsedMs(startNanos));
            } else {
                TrialContext ctx = new TrialContext(runId, caseDef.id(), epoch, effectiveUserId,
                        (int) Math.min(Integer.MAX_VALUE, Math.max(1, timeoutMs)), sink, workspace,
                        effectiveOverrides.agentModel(), effectiveOverrides.temperature(),
                        effectiveOverrides.systemPromptSuffix(), effectiveOverrides.judgeModel());
                execution = executeSolver(caseDef, ctx, timeoutMs, sink, startNanos);
                if (outcomeCollector != null && caseDef.assertions().hasOutcomeRules()) {
                    try {
                        outcomeEvidence = outcomeCollector.collect(caseDef, workspace);
                    } catch (Exception e) {
                        log.warn("[EVAL] outcome collection failed for case {} e{}: {}",
                                caseDef.id(), epoch, e.getMessage());
                        outcomeEvidence = null;
                    }
                }
            }
        } finally {
            try {
                cleanup = fixtureService != null
                        ? fixtureService.cleanup(effectiveUserId, seed)
                        : new EvalFixtureService.CleanupOutcome(true, List.of());
            } catch (Exception e) {
                cleanup = new EvalFixtureService.CleanupOutcome(false,
                        List.of("fixture cleanup threw: " + message(e)));
            }
            if (workspaceManager != null) {
                try {
                    workspaceManager.cleanup(workspace);
                } catch (Exception e) {
                    log.warn("[EVAL] workspace cleanup failed for case {} e{}: {}",
                            caseDef.id(), epoch, e.getMessage());
                }
            }
        }
        Instant finishedAt = Instant.now();

        FixtureEvidence fixtureEvidence = null;
        if (hasFixture) {
            List<String> fixtureErrors = new ArrayList<>(seed.errors());
            fixtureErrors.addAll(cleanup.errors());
            String seedStatus = seedFailed ? FixtureEvidence.STATUS_FAILED
                    : FixtureEvidence.STATUS_OK;
            String cleanupStatus;
            if (!cleanup.ok()) {
                cleanupStatus = FixtureEvidence.STATUS_FAILED;
            } else if (seed.hasCreatedResources()) {
                cleanupStatus = FixtureEvidence.STATUS_OK;
            } else {
                cleanupStatus = FixtureEvidence.STATUS_SKIPPED;
            }
            fixtureEvidence = new FixtureEvidence(seedStatus, cleanupStatus,
                    seed.memoryIds(), seed.knowledgeIds(), seed.mcpServerIds(),
                    seed.workspaceFiles(), List.copyOf(fixtureErrors));
        }

        List<TrialEvidence.TurnEvidence> turns = execution.turns().isEmpty()
                ? snapshot(sink) : execution.turns();
        String finalOutput = execution.finalOutput() != null ? execution.finalOutput()
                : (turns.isEmpty() ? null : turns.get(turns.size() - 1).output());
        List<TrialEvidence.ToolCallEvidence> toolCalls = execution.toolCalls().isEmpty()
                ? TrialEvidence.aggregateToolCalls(turns) : execution.toolCalls();
        long durationMs = execution.durationMs() > 0 ? execution.durationMs() : elapsedMs(startNanos);
        long inputTokens = execution.inputTokens() > 0 ? execution.inputTokens()
                : turns.stream().mapToLong(t -> t.tokenUsage().inputTokens()).sum();
        long outputTokens = execution.outputTokens() > 0 ? execution.outputTokens()
                : turns.stream().mapToLong(t -> t.tokenUsage().outputTokens()).sum();
        long totalTokens = execution.totalTokens() > 0 ? execution.totalTokens() : inputTokens + outputTokens;
        double cost = execution.cost() > 0 ? execution.cost()
                : turns.stream().mapToDouble(TrialEvidence.TurnEvidence::cost).sum();
        List<String> traceIds = execution.traceIds().isEmpty()
                ? turns.stream().map(TrialEvidence.TurnEvidence::traceId)
                .filter(id -> id != null && !id.isBlank()).toList()
                : execution.traceIds();

        TrialEvidence evidence = new TrialEvidence(
                caseDef.id(),
                caseDef.version(),
                epoch,
                execution.sessionId(),
                effectiveUserId,
                caseDef,
                turns,
                transcript(turns),
                finalOutput,
                durationMs,
                inputTokens,
                outputTokens,
                totalTokens,
                cost,
                toolCalls,
                traceIds,
                outcomeEvidence,
                fixtureEvidence);

        Verdict verdict;
        List<GraderResult> scores = new ArrayList<>();
        String errorMessage = execution.errorMessage();
        if (execution.status() == TrialExecution.Status.LIMIT) {
            verdict = Verdict.LIMIT;
        } else if (execution.status() == TrialExecution.Status.ERROR) {
            verdict = Verdict.ERROR;
        } else {
            for (EvalGrader grader : graders) {
                try {
                    scores.add(grader.grade(caseDef, evidence, effectiveOverrides.judgeModel()));
                } catch (Exception e) {
                    scores.add(GraderResult.error(grader.name(), grader.version(), true,
                            "grader threw exception: " + e.getMessage(),
                            java.util.Map.of("exception", e.getClass().getSimpleName())));
                }
            }
            TrialScorer.ScoreOutcome outcome = TrialScorer.score(caseDef, evidence, scores);
            verdict = outcome.verdict();
            scores = new ArrayList<>(outcome.scores());
            if (errorMessage == null || errorMessage.isBlank()) {
                errorMessage = outcome.reason();
            }
        }
        String resolvedQuery = turns.isEmpty() ? null : turns.get(turns.size() - 1).resolvedQuery();
        return new TrialRecord(
                trialId,
                runId,
                caseDef.id(),
                caseDef.version(),
                epoch,
                verdict,
                scores,
                evidence,
                traceIds,
                execution.sessionId(),
                resolvedQuery,
                finalOutput,
                inputTokens,
                outputTokens,
                totalTokens,
                cost,
                durationMs,
                errorMessage,
                startedAt,
                finishedAt,
                execution.retryCount(),
                createdAt == null ? Instant.now() : createdAt);
    }

    private TrialExecution executeSolver(EvalCase caseDef, TrialContext ctx, long timeoutMs,
                                         List<TrialEvidence.TurnEvidence> sink, long startNanos) {
        if (solver == null) {
            return TrialExecution.error("no EvalSolver configured", List.of(), null, List.of(), 0);
        }
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        Future<TrialExecution> future = executor.submit(() -> solver.execute(caseDef, ctx));
        try {
            TrialExecution execution = future.get(Math.max(1, timeoutMs), TimeUnit.MILLISECONDS);
            if (execution == null) {
                return TrialExecution.error("solver returned null", List.of(), null, List.of(),
                        elapsedMs(startNanos));
            }
            return execution;
        } catch (TimeoutException e) {
            future.cancel(true);
            return TrialExecution.limit("trial timeout after " + timeoutMs + "ms (hard limit)",
                    snapshot(sink), null, List.of(), elapsedMs(startNanos));
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return TrialExecution.error("solver exception: " + message(cause),
                    snapshot(sink), null, List.of(), elapsedMs(startNanos));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return TrialExecution.error("trial interrupted", snapshot(sink), null, List.of(),
                    elapsedMs(startNanos));
        } finally {
            executor.shutdownNow();
        }
    }

    private static List<TrialEvidence.TurnEvidence> snapshot(List<TrialEvidence.TurnEvidence> sink) {
        synchronized (sink) {
            return List.copyOf(sink);
        }
    }

    private static List<TrialEvidence.TranscriptMessage> transcript(List<TrialEvidence.TurnEvidence> turns) {
        List<TrialEvidence.TranscriptMessage> out = new ArrayList<>();
        for (TrialEvidence.TurnEvidence turn : turns) {
            if (turn.userMessage() != null) {
                out.add(new TrialEvidence.TranscriptMessage("user", turn.userMessage()));
            }
            if (turn.output() != null) {
                out.add(new TrialEvidence.TranscriptMessage("assistant", turn.output()));
            }
        }
        return List.copyOf(out);
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }

    private static String message(Throwable e) {
        if (e == null) {
            return "unknown";
        }
        return e.getMessage() == null || e.getMessage().isBlank()
                ? e.getClass().getSimpleName() : e.getMessage();
    }
}
