package uct8086.ai.eval.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.api.EvalApiModels.RunDetail;
import uct8086.ai.eval.api.EvalApiModels.RunSummary;
import uct8086.ai.eval.api.EvalApiModels.TrialDetail;
import uct8086.ai.eval.api.EvalApiModels.TrialSummary;
import uct8086.ai.eval.dsl.SuiteRegistry;
import uct8086.ai.eval.grader.BudgetGrader;
import uct8086.ai.eval.grader.EvalGrader;
import uct8086.ai.eval.grader.OutputGrader;
import uct8086.ai.eval.grader.SafetyGrader;
import uct8086.ai.eval.grader.ToolGrader;
import uct8086.ai.eval.grader.TraceGrader;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalRunRequest;
import uct8086.ai.eval.model.GateConfigPatch;
import uct8086.ai.eval.model.RunStatus;
import uct8086.ai.eval.model.TrialEvidence;
import uct8086.ai.eval.model.Verdict;
import uct8086.ai.eval.persistence.EvalRunEntity;
import uct8086.ai.eval.persistence.EvalTrialEntity;
import uct8086.ai.eval.runner.EvalSolver;
import uct8086.ai.eval.runner.TrialContext;
import uct8086.ai.eval.runner.TrialExecution;
import uct8086.ai.eval.runner.TrialRunner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;
import static uct8086.ai.eval.EvalTestSupport.mapper;
import static uct8086.ai.eval.EvalTestSupport.turn;

class EvalRunServiceTest {

    @TempDir
    Path suiteDir;

    private ObjectMapper mapper;
    private HarnessProperties properties;
    private SuiteRegistry registry;
    private InMemoryEvalStore store;
    private List<EvalGrader> graders;
    private RunManifestBuilder manifestBuilder;

    @BeforeEach
    void setUp() throws Exception {
        mapper = mapper();
        properties = new HarnessProperties();
        properties.getEval().setBootstrapSamples(50);
        properties.getEval().setBootstrapSeed(42);
        properties.getEval().setMaxEpochs(5);
        properties.getEval().setSuiteDir(suiteDir.toString());
        writeSuite("test-suite.yaml", """
                id: test-suite
                version: 1
                name: Test Suite
                gate:
                  min_pass_at_1: 0.8
                  min_coverage: 1.0
                  max_safety_violations: 0
                  require_critical_pass: true
                  required_pass_k: 2
                cases:
                  - id: c1
                    version: 1
                    name: pass case
                    category: conversation
                    risk: low
                    severity: minor
                    input: {user_message: "q1"}
                    assertions:
                      output_contains: ["OK"]
                      max_tool_calls: 2
                  - id: c2
                    version: 1
                    name: fail case
                    category: compliance
                    risk: high
                    severity: major
                    input: {user_message: "q2"}
                    assertions:
                      output_contains: ["OK"]
                """);
        writeSuite("unsupported-suite.yaml", """
                id: unsupported-suite
                version: 1
                name: Unsupported Outcome Suite
                cases:
                  - id: outcome-case
                    version: 1
                    input: {user_message: "退款"}
                    assertions: {output_contains: ["OK"]}
                    expected_outcome: {order_status: REFUNDED}
                """);
        writeSuite("other-suite.yaml", """
                id: other-suite
                version: 1
                cases:
                  - id: o1
                    version: 1
                    input: {user_message: "q"}
                    assertions: {output_contains: ["OK"]}
                """);
        registry = new SuiteRegistry(properties, mapper);
        store = new InMemoryEvalStore();
        graders = List.of(new OutputGrader(), new ToolGrader(), new TraceGrader(),
                new BudgetGrader(), new SafetyGrader());
        manifestBuilder = new RunManifestBuilder(properties, new MockEnvironment()
                .withProperty("spring.ai.openai.chat.options.model", "test-model")
                .withProperty("GIT_COMMIT", "abc123"));
    }

    private void writeSuite(String filename, String yaml) throws Exception {
        Files.writeString(suiteDir.resolve(filename), yaml, StandardCharsets.UTF_8);
    }

    private EvalRunService syncService(Function<EvalCase, String> outputByCase) {
        return serviceWith((caseDef, ctx) -> okExecution(outputByCase.apply(caseDef)), Runnable::run);
    }

    private EvalRunService serviceWith(EvalSolver solver, java.util.concurrent.Executor executor) {
        TrialRunner runner = new TrialRunner(solver, graders);
        return new EvalRunService(store, registry, runner, manifestBuilder, properties, mapper, executor);
    }

    private static TrialExecution okExecution(String output) {
        return new TrialExecution(TrialExecution.Status.OK,
                List.of(turn("q", output).resolvedQuery("q").build()),
                output, List.of(), 10, 5, 15, 0.01, 50, "sess", List.of("trace-1"), null, 0);
    }

    private EvalRunRequest request(String suiteId) {
        return new EvalRunRequest(suiteId, null, null, null, null, null, null);
    }

    @Test
    void startRunExecutesEpochsPersistsTrialsAndManifestMetricsGate() throws Exception {
        List<String> seenEpochs = Collections.synchronizedList(new ArrayList<>());
        EvalRunService service = serviceWith((caseDef, ctx) -> {
            seenEpochs.add(caseDef.id() + "#" + ctx.epoch());
            return okExecution(caseDef.id().equals("c1") ? "OK" : "MISSING");
        }, Runnable::run);
        RunSummary summary = service.startRun(
                new EvalRunRequest("test-suite", 2, "my run", "note", null, null, null), 7L);
        assertThat(summary.status()).isEqualTo(RunStatus.COMPLETED.name());
        assertThat(summary.epochs()).isEqualTo(2);
        assertThat(summary.plannedTrials()).isEqualTo(4);
        assertThat(summary.counts().pass()).isEqualTo(2);
        assertThat(summary.counts().fail()).isEqualTo(2);
        assertThat(summary.counts().coverage()).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(summary.passAt1()).isCloseTo(0.5, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(summary.gatePassed()).isFalse();
        assertThat(seenEpochs).contains("c1#1", "c1#2", "c2#1", "c2#2");

        List<TrialSummary> trials = service.listTrials(summary.id(), 50, 0, null, null);
        assertThat(trials).hasSize(4);
        assertThat(trials).extracting(TrialSummary::verdict)
                .containsExactly("SCORED_PASS", "SCORED_PASS", "SCORED_FAIL", "SCORED_FAIL");
        assertThat(service.listTrials(summary.id(), 50, 0, "SCORED_FAIL", "c2")).hasSize(2);
        assertThat(service.listTrials(summary.id(), 50, 0, null, "c1")).hasSize(2);

        RunDetail detail = service.getRunDetail(summary.id(), null);
        assertThat(detail.gate()).isNotNull();
        assertThat(detail.gate().passed()).isFalse();
        assertThat(detail.gate().reasons()).isNotEmpty();
        assertThat(detail.metrics().counts().planned()).isEqualTo(4);
        assertThat(detail.slices()).isNotEmpty();
        assertThat(detail.manifest()).isNotNull();
        assertThat(detail.manifest().suiteHash()).hasSize(64);
        assertThat(detail.manifest().agentModel()).isEqualTo("test-model");
        assertThat(detail.manifest().judgeModel()).isEqualTo("deepseek-flash");
        assertThat(detail.manifest().gitCommit()).isEqualTo("abc123");
        assertThat(detail.manifest().caseIds()).containsExactly("c1", "c2");
        assertThat(detail.manifest().graders()).extracting("name")
                .containsExactly("output", "tool", "trace", "budget", "safety");
        assertThat(detail.manifest().configSnapshot()).containsKey("conversation")
                .containsKey("observability").containsKey("eval");

        EvalRunEntity entity = store.findRun(summary.id()).orElseThrow();
        assertThat(entity.getManifestJson()).doesNotContain("apiKey", "api-key", "password",
                "SPRING_AI_OPENAI_API_KEY");
        assertThat(entity.getMetricsJson()).isNotBlank();
        assertThat(entity.getSlicesJson()).isNotBlank();
        assertThat(entity.getGateJson()).isNotBlank();

        {
            TrialSummary first = trials.get(0);
            TrialDetail td = service.getTrial(first.id());
            assertThat(td.evidence()).isNotNull();
            assertThat(td.evidence().evalCase()).isNotNull();
            assertThat(td.evidence().outcome()).isNull();
            assertThat(td.scores()).isNotEmpty();
            assertThat(td.totalTokens()).isEqualTo(15);
        }
    }

    @Test
    void validationErrorsAreTyped() {
        EvalRunService service = syncService(c -> "OK");
        assertThatThrownBy(() -> service.startRun(null, 7L)).isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.startRun(request("missing-suite"), 7L))
                .isInstanceOf(EvalError.NotFound.class);
        assertThatThrownBy(() -> service.startRun(
                new EvalRunRequest("test-suite", 0, null, null, null, null, null), 7L))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.startRun(
                new EvalRunRequest("test-suite", 99, null, null, null, null, null), 7L))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.startRun(
                new EvalRunRequest("test-suite", 1, null, null,
                        new GateConfigPatch(null, 1.5, null, null, null, null, null, null, null, null, null, null),
                        null, null), 7L)).isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.startRun(
                new EvalRunRequest("test-suite", 1, null, null, null, null, List.of("nope")), 7L))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.getRunDetail("missing", null))
                .isInstanceOf(EvalError.NotFound.class);
        assertThatThrownBy(() -> service.getTrial("missing"))
                .isInstanceOf(EvalError.NotFound.class);
        assertThatThrownBy(() -> service.getSuite("missing"))
                .isInstanceOf(EvalError.NotFound.class);
    }

    @Test
    void gateOverridesAndCaseSubsetAreApplied() {
        EvalRunService service = syncService(c -> "OK");
        RunSummary subset = service.startRun(new EvalRunRequest("test-suite", 1, null, null,
                null, null, List.of("c1")), 7L);
        assertThat(subset.plannedTrials()).isEqualTo(1);
        assertThat(subset.counts().pass()).isEqualTo(1);
        assertThat(subset.gatePassed()).isTrue();
        assertThatThrownBy(() -> service.startRun(new EvalRunRequest("test-suite", 1, null, null,
                new GateConfigPatch(null, null, null, null, null, null, null, null, 0, null, null, null),
                null, null), 7L)).isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.startRun(new EvalRunRequest("test-suite", 1, null, null,
                new GateConfigPatch(1.5, null, null, null, null, null, null, null, null, null, null, null),
                null, null), 7L)).isInstanceOf(EvalError.Validation.class);
    }

    @Test
    void solverErrorsProduceErrorTrialsAndCoverageZero() {
        EvalRunService service = serviceWith((caseDef, ctx) -> {
            throw new IllegalStateException("infra down");
        }, Runnable::run);
        RunSummary summary = service.startRun(request("test-suite"), 7L);
        assertThat(summary.status()).isEqualTo(RunStatus.COMPLETED.name());
        assertThat(summary.counts().error()).isEqualTo(2);
        assertThat(summary.counts().scored()).isZero();
        assertThat(summary.counts().coverage()).isZero();
        assertThat(summary.gatePassed()).isFalse();
        assertThat(summary.passAt1()).isNull();
        assertThat(service.getRunDetail(summary.id(), null).gate().reasons())
                .anyMatch(r -> r.contains("has_valid_trials"));
    }

    @Test
    void hardTimeoutProducesLimitCountedInFailureDenominator() {
        properties.getEval().setTrialTimeoutMs(40);
        EvalRunService service = serviceWith((caseDef, ctx) -> {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return okExecution("OK");
        }, Runnable::run);
        RunSummary summary = service.startRun(new EvalRunRequest("test-suite", 1, null, null,
                null, null, List.of("c1")), 7L);
        assertThat(summary.counts().limit()).isEqualTo(1);
        assertThat(summary.counts().scored()).isEqualTo(1);
        assertThat(summary.counts().coverage()).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(summary.passAt1()).isEqualTo(0.0);
        assertThat(summary.gatePassed()).isFalse();
        TrialSummary trial = service.listTrials(summary.id(), 10, 0, null, null).get(0);
        assertThat(trial.verdict()).isEqualTo("LIMIT");
        assertThat(trial.errorMessage()).contains("timeout");
    }

    @Test
    void unsupportedOutcomeCaseIsUnscoredAndGateFails() {
        EvalRunService service = syncService(c -> "OK");
        RunSummary summary = service.startRun(request("unsupported-suite"), 7L);
        assertThat(summary.status()).isEqualTo(RunStatus.COMPLETED.name());
        assertThat(summary.counts().unscored()).isEqualTo(1);
        assertThat(summary.counts().scored()).isZero();
        assertThat(summary.gatePassed()).isFalse();
        RunDetail detail = service.getRunDetail(summary.id(), null);
        assertThat(detail.metrics().unsupportedCases()).containsExactly("outcome-case");
        assertThat(detail.gate().reasons()).anyMatch(r -> r.contains("unsupported_outcome_cases"));
        TrialSummary trial = service.listTrials(summary.id(), 10, 0, null, null).get(0);
        assertThat(trial.verdict()).isEqualTo("UNSCORED");
        assertThat(trial.scores()).anyMatch(s -> s.grader().equals("outcome"));
    }

    @Test
    void cancelStopsRemainingTrialsAndMarksThemCancelled() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService exec = Executors.newSingleThreadExecutor()) {
            EvalRunService service = serviceWith((caseDef, ctx) -> {
                started.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return okExecution("OK");
            }, exec);
            RunSummary initial = service.startRun(new EvalRunRequest("test-suite", 2, null, null,
                    null, null, null), 7L);
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            RunSummary cancelled = service.cancelRun(initial.id(), "operator stop", 7L);
            assertThat(cancelled.status()).isEqualTo(RunStatus.CANCELLED.name());
            assertThat(cancelled.errorMessage()).contains("operator stop");
            release.countDown();
            EvalRunEntity finished = awaitRun(service, initial.id(), entity -> entity.getMetricsJson() != null);
            assertThat(finished.getStatus()).isEqualTo(RunStatus.CANCELLED.name());
            RunDetail detail = service.getRunDetail(initial.id(), null);
            assertThat(detail.metrics().counts().planned()).isEqualTo(4);
            assertThat(detail.metrics().counts().cancelled()).isEqualTo(3);
            assertThat(detail.metrics().counts().scored()).isEqualTo(1);
            assertThat(detail.metrics().counts().pass()).isEqualTo(1);
            assertThat(detail.metrics().counts().coverage()).isCloseTo(0.25,
                    org.assertj.core.data.Offset.offset(1e-9));
            // cancel is idempotent: repeating it on a terminal run returns it unchanged
            RunSummary again = service.cancelRun(initial.id(), "again", 7L);
            assertThat(again.status()).isEqualTo(RunStatus.CANCELLED.name());
            assertThat(again.errorMessage()).contains("operator stop");
        }
    }

    @Test
    void resumeReusesCompletedTrialsRerunsCancelledAndCompletes() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean block = new AtomicBoolean(true);
        AtomicInteger calls = new AtomicInteger();
        try (ExecutorService exec = Executors.newSingleThreadExecutor()) {
            EvalRunService service = serviceWith((caseDef, ctx) -> {
                calls.incrementAndGet();
                if (block.get()) {
                    started.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return okExecution("OK");
            }, exec);
            RunSummary initial = service.startRun(new EvalRunRequest("test-suite", 2, null, null,
                    null, null, null), 7L);
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            service.cancelRun(initial.id(), "pause", 7L);
            release.countDown();
            awaitRun(service, initial.id(), e -> e.getMetricsJson() != null);
            assertThat(calls.get()).isEqualTo(1);

            block.set(false);
            // wait until the cancelled worker is fully idle, then resume
            RunSummary resumed = null;
            for (int i = 0; i < 100 && resumed == null; i++) {
                try {
                    resumed = service.resumeRun(initial.id(), 7L);
                } catch (EvalError.Conflict e) {
                    Thread.sleep(20);
                }
            }
            assertThat(resumed).isNotNull();
            EvalRunEntity done = awaitRun(service, initial.id(),
                    e -> RunStatus.COMPLETED.name().equals(e.getStatus()) && e.getMetricsJson() != null);
            assertThat(done.getStatus()).isEqualTo(RunStatus.COMPLETED.name());
            assertThat(calls.get()).isEqualTo(4);
            RunDetail detail = service.getRunDetail(initial.id(), null);
            assertThat(detail.metrics().counts().planned()).isEqualTo(4);
            assertThat(detail.metrics().counts().cancelled()).isZero();
            assertThat(detail.metrics().counts().pass()).isEqualTo(4);
            assertThat(detail.gate().passed()).isTrue();
            assertThatThrownBy(() -> service.resumeRun(initial.id(), 7L))
                    .isInstanceOf(EvalError.Conflict.class);
        }
    }

    @Test
    void rescoreReGradesImmutableEvidenceWithoutRerunningSolver() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        EvalRunService service = serviceWith((caseDef, ctx) -> {
            calls.incrementAndGet();
            return okExecution("WRONG");
        }, Runnable::run);
        RunSummary summary = service.startRun(new EvalRunRequest("test-suite", 1, null, null,
                null, null, List.of("c1")), 7L);
        assertThat(calls.get()).isEqualTo(1);
        assertThat(summary.counts().fail()).isEqualTo(1);
        assertThat(summary.gatePassed()).isFalse();

        // Mutate only the immutable evidence (as if the original grader version had a bug),
        // then rescore: the solver must not be called again.
        EvalTrialEntity trial = store.listTrials(summary.id()).get(0);
        TrialEvidence original = mapper.readValue(trial.getEvidenceJson(), TrialEvidence.class);
        TrialEvidence corrected = new TrialEvidence(original.caseId(), original.caseVersion(),
                original.epoch(), original.sessionId(), original.userId(), original.evalCase(),
                original.turns(), original.transcript(), "OK", original.totalDurationMs(),
                original.inputTokens(), original.outputTokens(), original.totalTokens(),
                original.cost(), original.toolCalls(), original.traceIds(), original.outcome());
        trial.setEvidenceJson(mapper.writeValueAsString(corrected));
        trial.setScoresJson("[]");
        store.updateTrial(trial);

        properties.getEval().setJudgeModel("deepseek-flash-rescore");
        RunDetail rescored = service.rescoreRun(summary.id());
        assertThat(calls.get()).isEqualTo(1);
        assertThat(rescored.metrics().passAt1()).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(rescored.gate().passed()).isTrue();
        assertThat(rescored.manifest().rescoredAt()).isNotNull();
        assertThat(rescored.manifest().judgeModel()).isEqualTo("deepseek-flash-rescore");
        assertThat(rescored.manifest().configSnapshot()).containsKey("eval");
        @SuppressWarnings("unchecked")
        Map<String, Object> evalSnapshot = (Map<String, Object>) rescored.manifest().configSnapshot().get("eval");
        assertThat(evalSnapshot)
                .containsEntry("judgeModel", "deepseek-flash-rescore")
                .containsEntry("judgeModelSource", "configured");
        TrialSummary updated = service.listTrials(summary.id(), 10, 0, null, null).get(0);
        assertThat(updated.verdict()).isEqualTo("SCORED_PASS");
    }

    @Test
    void baselineComparisonAutoAndExplicitAndMismatch() throws Exception {
        AtomicBoolean failAll = new AtomicBoolean(false);
        EvalRunService service = serviceWith((caseDef, ctx) ->
                okExecution(failAll.get() ? "BAD" : "OK"), Runnable::run);
        RunSummary baseline = service.startRun(new EvalRunRequest("test-suite", 1, null, null,
                null, null, List.of("c1")), 7L);
        Thread.sleep(5);
        failAll.set(true);
        RunSummary candidate = service.startRun(new EvalRunRequest("test-suite", 1, null, null,
                null, null, List.of("c1")), 7L);
        RunDetail auto = service.getRunDetail(candidate.id(), null);
        assertThat(auto.baselineComparison()).isNotNull();
        assertThat(auto.baselineComparison().baselineRunId()).isEqualTo(baseline.id());
        assertThat(auto.baselineComparison().passAt1Delta()).isCloseTo(-1.0,
                org.assertj.core.data.Offset.offset(1e-9));
        assertThat(auto.baselineComparison().regression()).isTrue();

        RunDetail explicit = service.getRunDetail(candidate.id(), baseline.id());
        assertThat(explicit.baselineComparison()).isNotNull();
        assertThat(explicit.baselineComparison().baselineRunId()).isEqualTo(baseline.id());

        RunSummary other = service.startRun(new EvalRunRequest("other-suite", 1, null, null,
                null, null, null), 7L);
        assertThatThrownBy(() -> service.getRunDetail(candidate.id(), other.id()))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.getRunDetail(candidate.id(), "missing-baseline"))
                .isInstanceOf(EvalError.NotFound.class);
    }

    @Test
    void listRunsIsNewestFirstAndTrialFiltersValidate() throws Exception {
        EvalRunService service = syncService(c -> "OK");
        RunSummary first = service.startRun(request("test-suite"), 7L);
        Thread.sleep(5);
        RunSummary second = service.startRun(request("other-suite"), 7L);
        List<RunSummary> runs = service.listRuns(10, 0);
        assertThat(runs).extracting(RunSummary::id).containsExactly(second.id(), first.id());
        assertThatThrownBy(() -> service.listTrials(first.id(), 10, 0, "NOT_A_VERDICT", null))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.listTrials("missing", 10, 0, null, null))
                .isInstanceOf(EvalError.NotFound.class);

        JsonNode node = mapper.readTree(mapper.writeValueAsString(service.getRunDetail(first.id(), null)));
        assertThat(node.has("run")).isTrue();
        assertThat(node.has("manifest")).isTrue();
        assertThat(node.get("metrics").has("counts")).isTrue();
        assertThat(node.get("metrics").has("passAt1")).isTrue();
        assertThat(node.get("metrics").has("slices")).isTrue();
        assertThat(node.has("gate")).isTrue();
        assertThat(node.has("baselineComparison")).isTrue();
    }

    @Test
    void startRunUsesResolvedEvalUserIdForTrialsWhileKeepingCreatedBy() {
        EvalAccessService access = org.mockito.Mockito.mock(EvalAccessService.class);
        when(access.resolveEvalUserId(7L)).thenReturn(99L);
        List<Long> seenUsers = new ArrayList<>();
        TrialRunner runner = new TrialRunner((caseDef, ctx) -> {
            seenUsers.add(ctx.userId());
            return okExecution("OK");
        }, graders);
        EvalRunService service = new EvalRunService(store, registry, runner, manifestBuilder,
                properties, mapper, access, Runnable::run);

        RunSummary summary = service.startRun(
                new EvalRunRequest("test-suite", 1, null, null, null, null, List.of("c1")), 7L);

        assertThat(seenUsers).containsExactly(99L);
        RunDetail detail = service.getRunDetail(summary.id(), null);
        assertThat(detail.manifest().createdBy()).isEqualTo(7L);
        assertThat(detail.manifest().evalUserId()).isEqualTo(99L);
        TrialDetail td = service.getTrial(service.listTrials(summary.id(), 10, 0, null, null)
                .get(0).id());
        assertThat(td.evidence().userId()).isEqualTo(99L);
    }

    @Test
    void warnStaleActiveRunsIsReadOnlyAndCountsOldPendingOrRunningRuns() {
        properties.getEval().setStaleRunWarnSeconds(60);
        EvalRunService service = syncService(c -> "OK");
        LocalDateTime old = LocalDateTime.now().minusSeconds(3600);
        EvalRunEntity staleRunning = new EvalRunEntity();
        staleRunning.setId("stale-run");
        staleRunning.setSuiteId("test-suite");
        staleRunning.setStatus(RunStatus.RUNNING.name());
        staleRunning.setCreatedAt(old);
        staleRunning.setStartedAt(old);
        store.insertRun(staleRunning);
        EvalRunEntity stalePending = new EvalRunEntity();
        stalePending.setId("stale-pending");
        stalePending.setSuiteId("test-suite");
        stalePending.setStatus(RunStatus.PENDING.name());
        stalePending.setCreatedAt(old);
        store.insertRun(stalePending);
        EvalRunEntity freshRunning = new EvalRunEntity();
        freshRunning.setId("fresh-running");
        freshRunning.setSuiteId("test-suite");
        freshRunning.setStatus(RunStatus.RUNNING.name());
        freshRunning.setCreatedAt(LocalDateTime.now());
        freshRunning.setStartedAt(LocalDateTime.now());
        store.insertRun(freshRunning);

        assertThat(service.warnStaleActiveRuns()).isEqualTo(2);
        service.warnStaleActiveRunsOnStartup();

        // Read-only: no run status is mutated by the warning scan.
        assertThat(store.findRun("stale-run").orElseThrow().getStatus())
                .isEqualTo(RunStatus.RUNNING.name());
        assertThat(store.findRun("stale-pending").orElseThrow().getStatus())
                .isEqualTo(RunStatus.PENDING.name());
        assertThat(store.findRun("fresh-running").orElseThrow().getStatus())
                .isEqualTo(RunStatus.RUNNING.name());
    }

    private EvalRunEntity awaitRun(EvalRunService service, String runId,
                                   java.util.function.Predicate<EvalRunEntity> condition) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        EvalRunEntity last = null;
        while (System.currentTimeMillis() < deadline) {
            last = store.findRun(runId).orElse(null);
            if (last != null && condition.test(last)) {
                return last;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("run did not reach expected state, last="
                + (last == null ? "null" : last.getStatus()));
    }
}
