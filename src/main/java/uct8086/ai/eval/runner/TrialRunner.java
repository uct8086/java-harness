package uct8086.ai.eval.runner;

import org.springframework.stereotype.Component;
import uct8086.ai.eval.grader.EvalGrader;
import uct8086.ai.eval.grader.TrialScorer;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.TrialEvidence;
import uct8086.ai.eval.model.TrialRecord;
import uct8086.ai.eval.model.Verdict;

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
 */
@Component
public class TrialRunner {

    private final EvalSolver solver;
    private final List<EvalGrader> graders;

    public TrialRunner(EvalSolver solver, List<EvalGrader> graders) {
        this.solver = solver;
        this.graders = graders == null ? List.of() : List.copyOf(graders);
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
        Instant startedAt = Instant.now();
        List<TrialEvidence.TurnEvidence> sink = Collections.synchronizedList(new ArrayList<>());
        TrialContext ctx = new TrialContext(runId, caseDef.id(), epoch, userId,
                (int) Math.min(Integer.MAX_VALUE, Math.max(1, timeoutMs)), sink);
        TrialExecution execution;
        long startNanos = System.nanoTime();
        if (solver == null) {
            execution = TrialExecution.error("no EvalSolver configured", List.of(), null, List.of(), 0);
        } else {
            ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
            Future<TrialExecution> future = executor.submit(() -> solver.execute(caseDef, ctx));
            try {
                execution = future.get(Math.max(1, timeoutMs), TimeUnit.MILLISECONDS);
                if (execution == null) {
                    execution = TrialExecution.error("solver returned null", List.of(), null, List.of(),
                            elapsedMs(startNanos));
                }
            } catch (TimeoutException e) {
                future.cancel(true);
                execution = TrialExecution.limit("trial timeout after " + timeoutMs + "ms (hard limit)",
                        snapshot(sink), null, List.of(), elapsedMs(startNanos));
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                execution = TrialExecution.error("solver exception: "
                                + (cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage()),
                        snapshot(sink), null, List.of(), elapsedMs(startNanos));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                execution = TrialExecution.error("trial interrupted", snapshot(sink), null, List.of(),
                        elapsedMs(startNanos));
            } finally {
                executor.shutdownNow();
            }
        }
        Instant finishedAt = Instant.now();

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
                userId,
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
                null);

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
                    scores.add(grader.grade(caseDef, evidence));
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
}
