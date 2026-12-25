package uct8086.ai.eval.runner;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.grader.OutcomeGrader;
import uct8086.ai.eval.grader.OutputGrader;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalFixture;
import uct8086.ai.eval.model.FixtureEvidence;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.OutcomeEvidence;
import uct8086.ai.eval.model.TrialEvidence;
import uct8086.ai.eval.model.TrialRecord;
import uct8086.ai.eval.model.Verdict;
import uct8086.ai.eval.service.EvalAccessService;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static uct8086.ai.eval.EvalTestSupport.assertions;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;
import static uct8086.ai.eval.EvalTestSupport.outcome;
import static uct8086.ai.eval.EvalTestSupport.turn;

class TrialRunnerTest {

    private static TrialExecution ok(String output, List<TrialEvidence.TurnEvidence> turns) {
        return new TrialExecution(TrialExecution.Status.OK, turns, output, List.of(), 10, 5, 15,
                0.01, 50, "sess", List.of("trace-1"), null, 0);
    }

    @Test
    void runsSolverGradesAndBuildsEvidence() {
        EvalCase c = caseBuilder("c1").assertions(assertions().outputContains("OK").build()).build();
        AtomicInteger epochs = new AtomicInteger();
        EvalSolver solver = (caseDef, ctx) -> {
            epochs.set(ctx.epoch());
            return ok("OK done", List.of(turn("q", "OK done").resolvedQuery("q").build()));
        };
        TrialRunner runner = new TrialRunner(solver, List.of(new OutputGrader()));
        TrialRecord r = runner.runTrial("run-1", c, 2, 7L, 5000, Instant.now());
        assertThat(epochs.get()).isEqualTo(2);
        assertThat(r.verdict()).isEqualTo(Verdict.SCORED_PASS);
        assertThat(r.caseId()).isEqualTo("c1");
        assertThat(r.epoch()).isEqualTo(2);
        assertThat(r.finalOutput()).isEqualTo("OK done");
        assertThat(r.resolvedQuery()).isEqualTo("q");
        assertThat(r.scores()).hasSize(1);
        assertThat(r.scores().get(0).verdict()).isEqualTo(uct8086.ai.eval.model.GraderVerdict.PASS);
        assertThat(r.evidence().evalCase()).isEqualTo(c);
        assertThat(r.evidence().turns()).hasSize(1);
        assertThat(r.evidence().outcome()).isNull();
        assertThat(r.evidence().transcript()).extracting("role").containsExactly("user", "assistant");
        assertThat(r.traceIds()).containsExactly("trace-1");
    }

    @Test
    void gradingFailureIsScoredFail() {
        EvalCase c = caseBuilder("c1").assertions(assertions().outputContains("NOT_THERE").build()).build();
        TrialRunner runner = new TrialRunner((caseDef, ctx) -> ok("OK", List.of(turn("q", "OK").build())),
                List.of(new OutputGrader()));
        TrialRecord r = runner.runTrial("run-1", c, 1, 7L, 5000, Instant.now());
        assertThat(r.verdict()).isEqualTo(Verdict.SCORED_FAIL);
        assertThat(r.failureReasons()).anyMatch(s -> s.contains("NOT_THERE"));
    }

    @Test
    void hardTimeoutProducesLimitWithPartialEvidence() {
        EvalCase c = caseBuilder("c1").assertions(assertions().outputContains("OK").build()).build();
        EvalSolver slow = (caseDef, ctx) -> {
            ctx.turnSink().add(turn("q1", "partial").build());
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ok("late", List.of());
        };
        TrialRunner runner = new TrialRunner(slow, List.of(new OutputGrader()));
        long start = System.currentTimeMillis();
        TrialRecord r = runner.runTrial("run-1", c, 1, 7L, 40, Instant.now());
        long elapsed = System.currentTimeMillis() - start;
        assertThat(r.verdict()).isEqualTo(Verdict.LIMIT);
        assertThat(r.errorMessage()).contains("timeout");
        assertThat(r.evidence().turns()).hasSize(1);
        assertThat(r.evidence().turns().get(0).output()).isEqualTo("partial");
        assertThat(elapsed).isLessThan(1500);
    }

    @Test
    void solverExceptionAndErrorStatusMapToError() {
        EvalCase c = caseBuilder("c1").assertions(assertions().outputContains("OK").build()).build();
        TrialRunner throwing = new TrialRunner((caseDef, ctx) -> {
            throw new IllegalStateException("boom");
        }, List.of(new OutputGrader()));
        TrialRecord r1 = throwing.runTrial("run-1", c, 1, 7L, 5000, Instant.now());
        assertThat(r1.verdict()).isEqualTo(Verdict.ERROR);
        assertThat(r1.errorMessage()).contains("boom");

        TrialRunner errorStatus = new TrialRunner((caseDef, ctx) ->
                TrialExecution.error("agent failed", List.of(), "s", List.of(), 10),
                List.of(new OutputGrader()));
        TrialRecord r2 = errorStatus.runTrial("run-1", c, 1, 7L, 5000, Instant.now());
        assertThat(r2.verdict()).isEqualTo(Verdict.ERROR);
        assertThat(r2.errorMessage()).isEqualTo("agent failed");
        assertThat(r2.scores()).isEmpty();
    }

    @Test
    void graderExceptionIsReportedAsGraderError() {
        EvalCase c = caseBuilder("c1").assertions(assertions().outputContains("OK").build()).build();
        uct8086.ai.eval.grader.EvalGrader broken = new uct8086.ai.eval.grader.EvalGrader() {
            @Override
            public String name() {
                return "broken";
            }

            @Override
            public String version() {
                return "broken-v1";
            }

            @Override
            public GraderResult grade(EvalCase caseDef, TrialEvidence evidence) {
                throw new RuntimeException("grader bug");
            }
        };
        TrialRunner runner = new TrialRunner((caseDef, ctx) -> ok("OK", List.of(turn("q", "OK").build())),
                List.of(broken));
        TrialRecord r = runner.runTrial("run-1", c, 1, 7L, 5000, Instant.now());
        assertThat(r.verdict()).isEqualTo(Verdict.UNSCORED);
        assertThat(r.scores().get(0).verdict()).isEqualTo(uct8086.ai.eval.model.GraderVerdict.ERROR);
    }

    // ---------- A1 eval user resolution ----------

    @Test
    void resolvesDedicatedEvalUserForTrialExecutionAndEvidence() {
        EvalCase c = caseBuilder("c1").assertions(assertions().outputContains("OK").build()).build();
        EvalAccessService access = mock(EvalAccessService.class);
        when(access.resolveEvalUserId(7L)).thenReturn(99L);
        AtomicReference<Long> seenUser = new AtomicReference<>();
        EvalSolver solver = (caseDef, ctx) -> {
            seenUser.set(ctx.userId());
            return ok("OK", List.of(turn("q", "OK").build()));
        };
        TrialRunner runner = new TrialRunner(solver, List.of(new OutputGrader()), access,
                null, null, null);

        TrialRecord r = runner.runTrial("run-1", c, 1, 7L, 5000, Instant.now());

        assertThat(seenUser.get()).isEqualTo(99L);
        assertThat(r.evidence().userId()).isEqualTo(99L);
        assertThat(r.verdict()).isEqualTo(Verdict.SCORED_PASS);
    }

    // ---------- A2/A3 sandbox + fixture + outcome orchestration ----------

    private static HarnessProperties wsProperties(Path root, boolean keep) {
        HarnessProperties p = new HarnessProperties();
        p.getEval().setWorkspaceRoot(root.toString());
        p.getEval().setKeepWorkspace(keep);
        return p;
    }

    private static EvalCase fixtureCase() {
        return caseBuilder("fixture-case")
                .fixture(new EvalFixture(
                        List.of(new EvalFixture.MemoryFixture("fact", "fixture memory", null, null)),
                        List.of(), List.of(), Map.of("input/task.txt", "hello")))
                .assertions(assertions().outputContains("OK").build())
                .build();
    }

    @Test
    void seedsFixtureInSandboxPassesSandboxToSolverAndCleansUpFinally(@TempDir Path root)
            throws Exception {
        EvalCase c = fixtureCase();
        EvalAccessService access = mock(EvalAccessService.class);
        when(access.resolveEvalUserId(7L)).thenReturn(99L);
        EvalFixtureService fixtureService = mock(EvalFixtureService.class);
        EvalFixtureService.SeedOutcome seed = new EvalFixtureService.SeedOutcome(
                true, null, List.of("mem-1"), List.of(), List.of(),
                List.of("input/task.txt"), List.of());
        when(fixtureService.seed(eq(99L), any(EvalFixture.class), any(Path.class)))
                .thenAnswer(inv -> {
                    Path ws = inv.getArgument(2);
                    Files.createDirectories(ws.resolve("input"));
                    Files.writeString(ws.resolve("input/task.txt"), "hello", StandardCharsets.UTF_8);
                    return seed;
                });
        when(fixtureService.cleanup(99L, seed))
                .thenReturn(new EvalFixtureService.CleanupOutcome(true, List.of()));
        TrialWorkspaceManager workspaces = new TrialWorkspaceManager(wsProperties(root, false));
        AtomicReference<Path> seenWorkspace = new AtomicReference<>();
        AtomicReference<String> seededContent = new AtomicReference<>();
        EvalSolver solver = (caseDef, ctx) -> {
            seenWorkspace.set(ctx.workspace());
            try {
                seededContent.set(Files.readString(ctx.workspace().resolve("input/task.txt"),
                        StandardCharsets.UTF_8));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return ok("OK", List.of(turn("q", "OK").build()));
        };
        TrialRunner runner = new TrialRunner(solver, List.of(new OutputGrader()), access,
                fixtureService, workspaces, null);

        TrialRecord r = runner.runTrial("run-1", c, 1, 7L, 5000, Instant.now());

        assertThat(r.verdict()).isEqualTo(Verdict.SCORED_PASS);
        assertThat(seenWorkspace.get()).isNotNull();
        assertThat(seenWorkspace.get().startsWith(root.toAbsolutePath().normalize())).isTrue();
        assertThat(seededContent.get()).isEqualTo("hello");
        assertThat(Files.exists(seenWorkspace.get())).isFalse();
        verify(fixtureService).cleanup(99L, seed);
        FixtureEvidence evidence = r.evidence().fixture();
        assertThat(evidence).isNotNull();
        assertThat(evidence.seedStatus()).isEqualTo(FixtureEvidence.STATUS_OK);
        assertThat(evidence.cleanupStatus()).isEqualTo(FixtureEvidence.STATUS_OK);
        assertThat(evidence.memoryIds()).containsExactly("mem-1");
        assertThat(evidence.workspaceFiles()).containsExactly("input/task.txt");
    }

    @Test
    void fixtureSeedFailureMarksTrialErrorSkipsSolverAndStillCleansUp(@TempDir Path root) {
        EvalCase c = fixtureCase();
        EvalAccessService access = mock(EvalAccessService.class);
        when(access.resolveEvalUserId(7L)).thenReturn(99L);
        EvalFixtureService fixtureService = mock(EvalFixtureService.class);
        EvalFixtureService.SeedOutcome partial = new EvalFixtureService.SeedOutcome(
                false, "memory[0] seed failed: boom", List.of("mem-partial"), List.of(),
                List.of(), List.of(), List.of("memory[0] seed failed: boom"));
        when(fixtureService.seed(eq(99L), any(EvalFixture.class), any(Path.class)))
                .thenReturn(partial);
        when(fixtureService.cleanup(99L, partial))
                .thenReturn(new EvalFixtureService.CleanupOutcome(true, List.of()));
        TrialWorkspaceManager workspaces = new TrialWorkspaceManager(wsProperties(root, false));
        AtomicInteger solverCalls = new AtomicInteger();
        EvalSolver solver = (caseDef, ctx) -> {
            solverCalls.incrementAndGet();
            return ok("OK", List.of(turn("q", "OK").build()));
        };
        TrialRunner runner = new TrialRunner(solver, List.of(new OutputGrader()), access,
                fixtureService, workspaces, null);

        TrialRecord r = runner.runTrial("run-1", c, 1, 7L, 5000, Instant.now());

        assertThat(r.verdict()).isEqualTo(Verdict.ERROR);
        assertThat(r.errorMessage()).startsWith("fixture_seed_failed:")
                .contains("memory[0] seed failed: boom");
        assertThat(solverCalls.get()).isZero();
        verify(fixtureService).cleanup(99L, partial);
        assertThat(r.evidence().fixture().seedStatus()).isEqualTo(FixtureEvidence.STATUS_FAILED);
        assertThat(r.evidence().fixture().memoryIds()).containsExactly("mem-partial");
    }

    @Test
    void cleanupFailureIsRecordedInFixtureEvidenceWithoutFlippingVerdict(@TempDir Path root) {
        EvalCase c = fixtureCase();
        EvalFixtureService fixtureService = mock(EvalFixtureService.class);
        EvalFixtureService.SeedOutcome seed = new EvalFixtureService.SeedOutcome(
                true, null, List.of("m1"), List.of(), List.of(), List.of(), List.of());
        when(fixtureService.seed(any(), any(), any())).thenReturn(seed);
        when(fixtureService.cleanup(any(), eq(seed)))
                .thenReturn(new EvalFixtureService.CleanupOutcome(false,
                        List.of("memory cleanup failed for m1: db down")));
        TrialRunner runner = new TrialRunner(
                (caseDef, ctx) -> ok("OK", List.of(turn("q", "OK").build())),
                List.of(new OutputGrader()), null, fixtureService,
                new TrialWorkspaceManager(wsProperties(root, false)), null);

        TrialRecord r = runner.runTrial("run-1", c, 1, 7L, 5000, Instant.now());

        assertThat(r.verdict()).isEqualTo(Verdict.SCORED_PASS);
        assertThat(r.evidence().fixture().cleanupStatus()).isEqualTo(FixtureEvidence.STATUS_FAILED);
        assertThat(r.evidence().fixture().errors())
                .anyMatch(e -> e.contains("memory cleanup failed for m1"));
    }

    @Test
    void cleanupRunsOnSolverExceptionAndTimeoutPaths(@TempDir Path root) throws Exception {
        EvalCase c = fixtureCase();
        EvalFixtureService fixtureService = mock(EvalFixtureService.class);
        EvalFixtureService.SeedOutcome seed = new EvalFixtureService.SeedOutcome(
                true, null, List.of("m1"), List.of(), List.of(), List.of(), List.of());
        when(fixtureService.seed(any(), any(), any())).thenReturn(seed);
        when(fixtureService.cleanup(any(), eq(seed)))
                .thenReturn(new EvalFixtureService.CleanupOutcome(true, List.of()));
        TrialWorkspaceManager workspaces = new TrialWorkspaceManager(wsProperties(root, false));

        TrialRunner throwing = new TrialRunner((caseDef, ctx) -> {
            throw new IllegalStateException("solver boom");
        }, List.of(new OutputGrader()), null, fixtureService, workspaces, null);
        TrialRecord r1 = throwing.runTrial("run-1", c, 1, 7L, 5000, Instant.now());
        assertThat(r1.verdict()).isEqualTo(Verdict.ERROR);
        assertThat(r1.evidence().fixture().cleanupStatus()).isEqualTo(FixtureEvidence.STATUS_OK);

        AtomicReference<Path> timedOutWorkspace = new AtomicReference<>();
        TrialRunner slow = new TrialRunner((caseDef, ctx) -> {
            timedOutWorkspace.set(ctx.workspace());
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ok("late", List.of());
        }, List.of(new OutputGrader()), null, fixtureService, workspaces, null);
        TrialRecord r2 = slow.runTrial("run-1", c, 1, 7L, 40, Instant.now());
        assertThat(r2.verdict()).isEqualTo(Verdict.LIMIT);
        assertThat(r2.evidence().fixture().cleanupStatus()).isEqualTo(FixtureEvidence.STATUS_OK);
        Thread.sleep(100);
        assertThat(Files.exists(timedOutWorkspace.get())).isFalse();
        verify(fixtureService, org.mockito.Mockito.times(2)).cleanup(any(), eq(seed));
    }

    @Test
    void outcomeIsCollectedBeforeCleanupGradedAndWorkspaceDeleted(@TempDir Path root)
            throws Exception {
        EvalCase c = caseBuilder("outcome-case")
                .assertions(assertions().outcome(outcome(
                        List.of("out/report.md"), List.of(),
                        Map.of("out/report.md", List.of("结论", "12.5")),
                        Map.of(), Map.of(), Map.of(), List.of())).build())
                .build();
        HarnessProperties props = wsProperties(root, false);
        TrialWorkspaceManager workspaces = new TrialWorkspaceManager(props);
        OutcomeCollector collector = new OutcomeCollector(props);
        AtomicReference<Path> seenWorkspace = new AtomicReference<>();
        EvalSolver solver = (caseDef, ctx) -> {
            seenWorkspace.set(ctx.workspace());
            try {
                Path out = ctx.workspace().resolve("out");
                Files.createDirectories(out);
                Files.writeString(out.resolve("report.md"), "结论：12.5 天", StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return ok("done", List.of(turn("q", "done").build()));
        };
        TrialRunner runner = new TrialRunner(solver,
                List.of(new OutputGrader(), new OutcomeGrader()),
                null, null, workspaces, collector);

        TrialRecord r = runner.runTrial("run-1", c, 1, 7L, 5000, Instant.now());

        assertThat(r.verdict()).isEqualTo(Verdict.SCORED_PASS);
        OutcomeEvidence outcome = r.evidence().outcome();
        assertThat(outcome).isNotNull();
        assertThat(outcome.workspace().files())
                .extracting(OutcomeEvidence.FileEvidence::path)
                .containsExactly("out/report.md");
        assertThat(outcome.workspace().find("out/report.md").content()).contains("12.5");
        assertThat(r.scores()).extracting("grader").contains("outcome");
        assertThat(Files.exists(seenWorkspace.get())).isFalse();
    }

    @Test
    void keepWorkspaceRetainsSandboxDirectory(@TempDir Path root) throws Exception {
        EvalCase c = caseBuilder("keep-case")
                .assertions(assertions().outputContains("OK").build()).build();
        TrialWorkspaceManager workspaces = new TrialWorkspaceManager(wsProperties(root, true));
        AtomicReference<Path> seenWorkspace = new AtomicReference<>();
        TrialRunner runner = new TrialRunner((caseDef, ctx) -> {
            seenWorkspace.set(ctx.workspace());
            return ok("OK", List.of(turn("q", "OK").build()));
        }, List.of(new OutputGrader()), null, null, workspaces, null);

        TrialRecord r = runner.runTrial("run-1", c, 1, 7L, 5000, Instant.now());

        assertThat(r.verdict()).isEqualTo(Verdict.SCORED_PASS);
        assertThat(seenWorkspace.get()).isNotNull();
        assertThat(Files.isDirectory(seenWorkspace.get())).isTrue();
        // cleanup manually so @TempDir deletion stays easy
        TrialWorkspaceManager.deleteRecursively(seenWorkspace.get());
    }
}
