package uct8086.ai.eval.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.EvalTestSupport;
import uct8086.ai.eval.api.EvalApiModels;
import uct8086.ai.eval.api.EvalApiModels.ExperimentRequest;
import uct8086.ai.eval.api.EvalApiModels.ExperimentRun;
import uct8086.ai.eval.api.EvalApiModels.ExperimentVariant;
import uct8086.ai.eval.api.EvalApiModels.ExperimentView;
import uct8086.ai.eval.api.EvalApiModels.RunDetail;
import uct8086.ai.eval.api.EvalApiModels.RunSummary;
import uct8086.ai.eval.dsl.SuiteRegistry;
import uct8086.ai.eval.grader.EvalGrader;
import uct8086.ai.eval.grader.OutputGrader;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalFixture;
import uct8086.ai.eval.model.EvalRunRequest;
import uct8086.ai.eval.model.EvalSuite;
import uct8086.ai.eval.model.GraderDescriptor;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.GraderVerdict;
import uct8086.ai.eval.model.RunManifest;
import uct8086.ai.eval.model.RunStatus;
import uct8086.ai.eval.model.TrialEvidence;
import uct8086.ai.eval.persistence.EvalRunEntity;
import uct8086.ai.eval.runner.EvalSolver;
import uct8086.ai.eval.runner.TrialContext;
import uct8086.ai.eval.runner.TrialExecution;
import uct8086.ai.eval.runner.TrialRunner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uct8086.ai.eval.EvalTestSupport.mapper;
import static uct8086.ai.eval.EvalTestSupport.turn;

/** P2-A: single-run model/temperature/prompt overrides + A/B experiment service. */
class EvalRunServiceOverridesTest {

    @TempDir
    Path suiteDir;

    private ObjectMapper mapper;
    private HarnessProperties properties;
    private SuiteRegistry registry;
    private InMemoryEvalStore store;
    private RunManifestBuilder manifestBuilder;

    @BeforeEach
    void setUp() throws Exception {
        mapper = mapper();
        properties = new HarnessProperties();
        properties.setModel("configured-model");
        properties.setTemperature(0.7);
        properties.getEval().setJudgeModel("configured-judge");
        properties.getEval().setBootstrapSamples(50);
        properties.getEval().setBootstrapSeed(42);
        properties.getEval().setMaxEpochs(5);
        properties.getEval().setSuiteDir(suiteDir.toString());
        Files.writeString(suiteDir.resolve("test-suite.yaml"), """
                id: test-suite
                version: 1
                name: Test Suite
                gate:
                  min_coverage: 1.0
                  max_safety_violations: 0
                  require_critical_pass: true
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
                  - id: c2
                    version: 1
                    name: pass case 2
                    category: conversation
                    risk: low
                    severity: minor
                    input: {user_message: "q2"}
                    assertions:
                      output_contains: ["OK"]
                """, StandardCharsets.UTF_8);
        registry = new SuiteRegistry(properties, mapper);
        store = new InMemoryEvalStore();
        manifestBuilder = new RunManifestBuilder(properties, new MockEnvironment()
                .withProperty("spring.ai.openai.chat.options.model", "test-model"));
    }

    private static TrialExecution okExecution(String output) {
        return new TrialExecution(TrialExecution.Status.OK,
                List.of(turn("q", output).resolvedQuery("q").build()),
                output, List.of(), 10, 5, 15, 0.01, 50, "sess", List.of("trace-1"), null, 0);
    }

    private EvalRunService serviceWith(EvalSolver solver, List<EvalGrader> graders,
                                       java.util.concurrent.Executor executor, EvalStore targetStore) {
        TrialRunner runner = new TrialRunner(solver, graders);
        return new EvalRunService(targetStore, registry, runner, manifestBuilder, properties,
                mapper, executor);
    }

    private EvalRunService syncService(EvalSolver solver) {
        return serviceWith(solver, List.of(new OutputGrader()), Runnable::run, store);
    }

    private static EvalRunRequest overrideRequest(String agentModel, String judgeModel, Double temperature,
                                                  String suffix, String promptVariant, String variantName) {
        return new EvalRunRequest("test-suite", 1, "override run", "note", null, null,
                List.of("c1"), agentModel, judgeModel, temperature, suffix, promptVariant, variantName);
    }

    @Test
    void singleRunOverridesReachTrialContextJudgeAndManifest() {
        List<TrialContext> contexts = Collections.synchronizedList(new ArrayList<>());
        List<String> seenJudgeModels = Collections.synchronizedList(new ArrayList<>());
        EvalGrader judgeProbe = new EvalGrader() {
            @Override
            public String name() {
                return "judge-probe";
            }

            @Override
            public String version() {
                return "v1";
            }

            @Override
            public GraderResult grade(EvalCase caseDef, TrialEvidence evidence) {
                seenJudgeModels.add("DEFAULT");
                return GraderResult.skip(name(), version(), "ok");
            }

            @Override
            public GraderResult grade(EvalCase caseDef, TrialEvidence evidence,
                                      String judgeModelOverride) {
                seenJudgeModels.add(judgeModelOverride);
                return GraderResult.skip(name(), version(), "ok");
            }
        };
        EvalSolver solver = (caseDef, ctx) -> {
            contexts.add(ctx);
            return okExecution("OK");
        };
        EvalRunService service = serviceWith(solver, List.of(new OutputGrader(), judgeProbe),
                Runnable::run, store);

        RunSummary summary = service.startRun(overrideRequest("override-model", "override-judge",
                0.25, "  Be concise.\u0007  ", "pe-v1", "variant-a"), 7L);

        assertThat(summary.status()).isEqualTo(RunStatus.COMPLETED.name());
        assertThat(summary.variantName()).isEqualTo("variant-a");
        assertThat(contexts).hasSize(1);
        TrialContext ctx = contexts.get(0);
        assertThat(ctx.agentModel()).isEqualTo("override-model");
        assertThat(ctx.temperature()).isEqualTo(0.25);
        assertThat(ctx.systemPromptSuffix()).isEqualTo("Be concise.");
        assertThat(ctx.judgeModel()).isEqualTo("override-judge");
        assertThat(seenJudgeModels).containsExactly("override-judge");

        RunDetail detail = service.getRunDetail(summary.id(), null);
        RunManifest manifest = detail.manifest();
        assertThat(manifest.agentModel()).isEqualTo("override-model");
        assertThat(manifest.judgeModel()).isEqualTo("override-judge");
        assertThat(manifest.temperature()).isEqualTo(0.25);
        assertThat(manifest.promptVariant()).isEqualTo("pe-v1");
        assertThat(manifest.systemPromptSuffix()).isEqualTo("Be concise.");
        assertThat(manifest.systemPromptHash()).hasSize(64);
        assertThat(manifest.toolSchemasHash()).hasSize(64);
        assertThat(manifest.systemPromptSuffixHash()).hasSize(64);
        Map<?, ?> evalSnap = (Map<?, ?>) manifest.configSnapshot().get("eval");
        assertThat(evalSnap.get("judgeModelSource")).isEqualTo("run-override");
    }

    @Test
    void defaultRequestKeepsConfiguredBehaviorUnchanged() {
        List<TrialContext> contexts = Collections.synchronizedList(new ArrayList<>());
        List<String> seenJudgeModels = Collections.synchronizedList(new ArrayList<>());
        EvalGrader judgeProbe = new EvalGrader() {
            @Override
            public String name() {
                return "judge-probe";
            }

            @Override
            public String version() {
                return "v1";
            }

            @Override
            public GraderResult grade(EvalCase caseDef, TrialEvidence evidence) {
                seenJudgeModels.add("DEFAULT");
                return GraderResult.skip(name(), version(), "ok");
            }

            @Override
            public GraderResult grade(EvalCase caseDef, TrialEvidence evidence,
                                      String judgeModelOverride) {
                seenJudgeModels.add(judgeModelOverride == null ? "NULL" : judgeModelOverride);
                return GraderResult.skip(name(), version(), "ok");
            }
        };
        EvalSolver solver = (caseDef, ctx) -> {
            contexts.add(ctx);
            return okExecution("OK");
        };
        EvalRunService service = serviceWith(solver, List.of(new OutputGrader(), judgeProbe),
                Runnable::run, store);

        RunSummary summary = service.startRun(new EvalRunRequest("test-suite", 1, null, null,
                null, null, List.of("c1")), 7L);

        assertThat(summary.variantName()).isNull();
        assertThat(summary.experimentId()).isNull();
        TrialContext ctx = contexts.get(0);
        assertThat(ctx.agentModel()).isNull();
        assertThat(ctx.temperature()).isNull();
        assertThat(ctx.systemPromptSuffix()).isNull();
        assertThat(ctx.judgeModel()).isNull();
        assertThat(seenJudgeModels).containsExactly("NULL");

        RunManifest manifest = service.getRunDetail(summary.id(), null).manifest();
        assertThat(manifest.agentModel()).isEqualTo("configured-model");
        assertThat(manifest.judgeModel()).isEqualTo("configured-judge");
        assertThat(manifest.temperature()).isEqualTo(0.7);
        assertThat(manifest.systemPromptSuffix()).isNull();
        assertThat(manifest.promptVariant()).isNull();
        assertThat(manifest.systemPromptHash()).hasSize(64);
        assertThat(manifest.toolSchemasHash()).hasSize(64);
        Map<?, ?> evalSnap = (Map<?, ?>) manifest.configSnapshot().get("eval");
        assertThat(evalSnap.get("judgeModelSource")).isEqualTo("configured");
    }

    @Test
    void invalidOverrideValuesAreRejectedWithValidationErrors() {
        EvalRunService service = syncService((caseDef, ctx) -> okExecution("OK"));

        assertThatThrownBy(() -> service.startRun(overrideRequest("bad model", null, null,
                null, null, null), 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("agentModel");
        assertThatThrownBy(() -> service.startRun(overrideRequest(null, "bad\nmodel", null,
                null, null, null), 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("judgeModel");
        assertThatThrownBy(() -> service.startRun(overrideRequest(null, null, 2.5,
                null, null, null), 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("temperature");
        assertThatThrownBy(() -> service.startRun(overrideRequest(null, null, -0.1,
                null, null, null), 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("temperature");
        assertThatThrownBy(() -> service.startRun(overrideRequest(null, null, Double.NaN,
                null, null, null), 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("temperature");
        assertThatThrownBy(() -> service.startRun(overrideRequest(null, null, null,
                "x".repeat(2001), null, null), 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("systemPromptSuffix");
        assertThatThrownBy(() -> service.startRun(overrideRequest(null, null, null,
                null, "p".repeat(65), null), 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("promptVariant");
        assertThatThrownBy(() -> service.startRun(overrideRequest(null, null, null,
                null, null, "v".repeat(65)), 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("variantName");
        assertThat(store.listRuns(10, 0)).isEmpty();
    }

    @Test
    void concurrentRunsWithDifferentOverridesStayIsolated() throws Exception {
        CountDownLatch bothStarted = new CountDownLatch(2);
        Map<String, TrialContext> byRun = new ConcurrentHashMap<>();
        EvalSolver solver = (caseDef, ctx) -> {
            byRun.put(ctx.runId(), ctx);
            bothStarted.countDown();
            try {
                bothStarted.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return okExecution("OK");
        };
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            EvalRunService service = serviceWith(solver, List.of(new OutputGrader()), executor, store);
            RunSummary runA = service.startRun(overrideRequest("model-a", "judge-a", 0.1,
                    "suffix-a", "variant-a", "a"), 7L);
            RunSummary runB = service.startRun(overrideRequest("model-b", "judge-b", 0.9,
                    "suffix-b", "variant-b", "b"), 7L);
            assertThat(bothStarted.await(5, TimeUnit.SECONDS)).isTrue();
            awaitCompleted(runA.id());
            awaitCompleted(runB.id());

            TrialContext ctxA = byRun.get(runA.id());
            TrialContext ctxB = byRun.get(runB.id());
            assertThat(ctxA.agentModel()).isEqualTo("model-a");
            assertThat(ctxA.temperature()).isEqualTo(0.1);
            assertThat(ctxA.systemPromptSuffix()).isEqualTo("suffix-a");
            assertThat(ctxA.judgeModel()).isEqualTo("judge-a");
            assertThat(ctxB.agentModel()).isEqualTo("model-b");
            assertThat(ctxB.temperature()).isEqualTo(0.9);
            assertThat(ctxB.systemPromptSuffix()).isEqualTo("suffix-b");
            assertThat(ctxB.judgeModel()).isEqualTo("judge-b");

            RunManifest manifestA = service.getRunDetail(runA.id(), null).manifest();
            RunManifest manifestB = service.getRunDetail(runB.id(), null).manifest();
            assertThat(manifestA.agentModel()).isEqualTo("model-a");
            assertThat(manifestA.judgeModel()).isEqualTo("judge-a");
            assertThat(manifestA.systemPromptSuffix()).isEqualTo("suffix-a");
            assertThat(manifestB.agentModel()).isEqualTo("model-b");
            assertThat(manifestB.judgeModel()).isEqualTo("judge-b");
            assertThat(manifestB.systemPromptSuffix()).isEqualTo("suffix-b");
            // Global config is untouched.
            assertThat(properties.getModel()).isEqualTo("configured-model");
            assertThat(properties.getEval().getJudgeModel()).isEqualTo("configured-judge");
            assertThat(properties.getTemperature()).isEqualTo(0.7);
        } finally {
            executor.shutdownNow();
        }
    }

    private EvalRunEntity awaitCompleted(String runId) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            EvalRunEntity run = store.findRun(runId).orElseThrow();
            if (RunStatus.COMPLETED.name().equals(run.getStatus())
                    || RunStatus.FAILED.name().equals(run.getStatus())) {
                return run;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("run did not complete in time: " + runId);
    }

    @Test
    void startExperimentCreatesRunsWithSharedMetadataOverridesAndBaselineDeltas() {
        EvalSolver solver = (caseDef, ctx) -> okExecution("OK");
        EvalRunService sync = syncService(solver);
        RunSummary baseline = sync.startRun(new EvalRunRequest("test-suite", 1, "baseline", null,
                null, null, List.of("c1")), 7L);

        ExperimentRequest request = new ExperimentRequest("exp-1", "test-suite", 1, "note",
                null, baseline.id(), List.of(
                new ExperimentVariant("control", null, null, null, null, null, "control note"),
                new ExperimentVariant("candidate", "model-candidate", "judge-candidate", 0.2,
                        "Be brief.", "pe-v2", "candidate note")));
        ExperimentView created = sync.startExperiment(request, 7L);

        assertThat(created.experimentId()).isNotBlank();
        assertThat(created.name()).isEqualTo("exp-1");
        assertThat(created.suiteId()).isEqualTo("test-suite");
        assertThat(created.status()).isEqualTo("COMPLETED");
        assertThat(created.runs()).hasSize(2);

        ExperimentRun control = created.runs().stream()
                .filter(r -> "control".equals(r.variantName())).findFirst().orElseThrow();
        ExperimentRun candidate = created.runs().stream()
                .filter(r -> "candidate".equals(r.variantName())).findFirst().orElseThrow();
        assertThat(control.run().experimentId()).isEqualTo(created.experimentId());
        assertThat(control.run().experimentName()).isEqualTo("exp-1");
        assertThat(control.run().variantName()).isEqualTo("control");
        assertThat(control.status()).isEqualTo("COMPLETED");
        assertThat(control.metrics()).isNotNull();
        assertThat(control.metrics().passAt1()).isCloseTo(1.0,
                org.assertj.core.data.Offset.offset(1e-9));
        assertThat(control.baselineComparison()).isNotNull();
        assertThat(control.baselineComparison().baselineRunId()).isEqualTo(baseline.id());
        assertThat(control.variant().agentModel()).isEqualTo("configured-model");
        assertThat(candidate.variant().agentModel()).isEqualTo("model-candidate");
        assertThat(candidate.variant().judgeModel()).isEqualTo("judge-candidate");
        assertThat(candidate.variant().temperature()).isEqualTo(0.2);
        assertThat(candidate.variant().systemPromptSuffix()).isEqualTo("Be brief.");
        assertThat(candidate.variant().promptVariant()).isEqualTo("pe-v2");
        assertThat(candidate.metrics().safety()).isNotNull();
        assertThat(candidate.metrics().p95DurationMs()).isNotNull();
        assertThat(candidate.metrics().costPerSuccess()).isNotNull();

        ExperimentView fetched = sync.getExperiment(created.experimentId());
        assertThat(fetched.runs()).hasSize(2);

        List<EvalApiModels.ExperimentSummary> list = sync.listExperiments("test-suite");
        assertThat(list).anySatisfy(s -> {
            if (created.experimentId().equals(s.experimentId())) {
                assertThat(s.runCount()).isEqualTo(2);
                assertThat(s.name()).isEqualTo("exp-1");
                assertThat(s.status()).isEqualTo("COMPLETED");
            }
        });
        assertThat(sync.listExperiments("other-suite")).isEmpty();
    }

    @Test
    void experimentValidationCoversVariantCountNamesFieldsSuiteAndUnknownId() {
        EvalRunService sync = syncService((caseDef, ctx) -> okExecution("OK"));

        assertThatThrownBy(() -> sync.getExperiment("missing"))
                .isInstanceOf(EvalError.NotFound.class);

        assertThatThrownBy(() -> sync.startExperiment(new ExperimentRequest("e", "test-suite", 1,
                null, null, null, List.of()), 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("between 1 and 8");

        List<ExperimentVariant> tooMany = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            tooMany.add(new ExperimentVariant("v" + i, null, null, null, null, null, null));
        }
        assertThatThrownBy(() -> sync.startExperiment(new ExperimentRequest("e", "test-suite", 1,
                null, null, null, tooMany), 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("between 1 and 8");

        assertThatThrownBy(() -> sync.startExperiment(new ExperimentRequest("e", "test-suite", 1,
                null, null, null, List.of(new ExperimentVariant("dup", null, null, null, null, null, null),
                new ExperimentVariant("DUP", null, null, null, null, null, null))), 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("duplicate variant name");

        assertThatThrownBy(() -> sync.startExperiment(new ExperimentRequest("e", "test-suite", 1,
                null, null, null, List.of(new ExperimentVariant(" ", null, null, null, null, null, null))), 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("variant.name is required");

        assertThatThrownBy(() -> sync.startExperiment(new ExperimentRequest("e", "test-suite", 1,
                null, null, null, List.of(new ExperimentVariant("bad", null, null, 3.0, null, null, null))), 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("temperature");

        assertThatThrownBy(() -> sync.startExperiment(new ExperimentRequest("e", "missing-suite", 1,
                null, null, null, List.of(new ExperimentVariant("v", null, null, null, null, null, null))), 7L))
                .isInstanceOf(EvalError.NotFound.class);

        assertThatThrownBy(() -> sync.startExperiment(new ExperimentRequest("e", null, 1,
                null, null, null, List.of(new ExperimentVariant("op", null, null, null, null, null, null))), 7L))
                .isInstanceOf(EvalError.Validation.class)
                .hasMessageContaining("suiteId");
    }

    @Test
    void experimentCreationFailureMarksAlreadyInsertedRunsFailedAndStartsNothing() {
        List<String> solverCalls = Collections.synchronizedList(new ArrayList<>());
        EvalSolver solver = (caseDef, ctx) -> {
            solverCalls.add(ctx.runId());
            return okExecution("OK");
        };
        InMemoryEvalStore failingStore = new InMemoryEvalStore() {
            private int inserts;

            @Override
            public synchronized void insertRun(EvalRunEntity run) {
                inserts++;
                if (inserts == 2) {
                    throw new IllegalStateException("db insert failed");
                }
                super.insertRun(run);
            }
        };
        EvalRunService service = serviceWith(solver, List.of(new OutputGrader()), Runnable::run,
                failingStore);

        ExperimentRequest request = new ExperimentRequest("exp-fail", "test-suite", 1, null,
                null, null, List.of(
                new ExperimentVariant("v1", null, null, null, null, null, null),
                new ExperimentVariant("v2", null, null, null, null, null, null)));
        assertThatThrownBy(() -> service.startExperiment(request, 7L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("db insert failed");

        List<EvalRunEntity> rows = failingStore.listRuns(10, 0);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getStatus()).isEqualTo(RunStatus.FAILED.name());
        assertThat(rows.get(0).getErrorMessage()).contains("experiment creation failed");
        assertThat(solverCalls).isEmpty();
    }
}
