package uct8086.ai.eval.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.EvalTestSupport;
import uct8086.ai.eval.InMemoryCustomCaseMapper;
import uct8086.ai.eval.api.EvalApiModels.RunDetail;
import uct8086.ai.eval.api.EvalApiModels.RunSummary;
import uct8086.ai.eval.api.EvalApiModels.SuiteDetail;
import uct8086.ai.eval.api.EvalApiModels.SuiteSummary;
import uct8086.ai.eval.api.EvalApiModels.TrialDetail;
import uct8086.ai.eval.dsl.SuiteRegistry;
import uct8086.ai.eval.grader.EvalGrader;
import uct8086.ai.eval.grader.OutputGrader;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalRunRequest;
import uct8086.ai.eval.model.RunStatus;
import uct8086.ai.eval.persistence.EvalCustomCaseEntity;
import uct8086.ai.eval.runner.TrialExecution;
import uct8086.ai.eval.runner.TrialRunner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;
import static uct8086.ai.eval.EvalTestSupport.mapper;
import static uct8086.ai.eval.EvalTestSupport.turn;

class EvalCustomCaseRunTest {

    @TempDir
    Path suiteDir;

    private ObjectMapper objectMapper;
    private HarnessProperties props;
    private InMemoryCustomCaseMapper customMapper;
    private SuiteRegistry registry;
    private InMemoryEvalStore store;
    private List<EvalGrader> graders;
    private RunManifestBuilder manifestBuilder;

    @BeforeEach
    void setUp() {
        objectMapper = mapper();
        props = new HarnessProperties();
        props.getEval().setBootstrapSamples(50);
        props.getEval().setBootstrapSeed(42);
        props.getEval().setMaxEpochs(5);
        props.getEval().setSuiteDir(suiteDir.toString());
        customMapper = new InMemoryCustomCaseMapper();
        registry = new SuiteRegistry(props, objectMapper, customMapper);
        store = new InMemoryEvalStore();
        graders = List.of(new OutputGrader());
        manifestBuilder = new RunManifestBuilder(props, new MockEnvironment()
                .withProperty("spring.ai.openai.chat.options.model", "test-model")
                .withProperty("GIT_COMMIT", "abc123"));
    }

    private void putCustomCase(String suiteId, String caseId, String expectedPhrase) throws Exception {
        EvalCase caseDef = caseBuilder(caseId)
                .category("regression")
                .turns("question " + caseId)
                .assertions(EvalTestSupport.assertions().outputContains(expectedPhrase).build())
                .build();
        EvalCustomCaseEntity entity = new EvalCustomCaseEntity();
        entity.setSuiteId(suiteId);
        entity.setCaseId(caseId);
        entity.setVersion(1);
        entity.setCaseJson(objectMapper.writeValueAsString(caseDef));
        entity.setEnabled(true);
        entity.setSourceTraceId("trace-" + caseId);
        entity.setCreatedAt(LocalDateTime.now());
        entity.setUpdatedAt(LocalDateTime.now());
        customMapper.rawPut(entity);
    }

    private EvalRunService syncService() {
        TrialRunner runner = new TrialRunner((caseDef, ctx) -> new TrialExecution(
                TrialExecution.Status.OK,
                List.of(turn("q", "OK").resolvedQuery("q").build()),
                "OK", List.of(), 10, 5, 15, 0.01, 50, "sess", List.of("trace-1"), null, 0),
                graders);
        return new EvalRunService(store, registry, runner, manifestBuilder, props, objectMapper,
                Runnable::run);
    }

    @Test
    void startRunRescoreAndListingWorkForCustomOnlySuite() throws Exception {
        putCustomCase("custom-cases", "reg-1", "OK");
        EvalRunService service = syncService();

        RunSummary summary = service.startRun(new EvalRunRequest(
                "custom-cases", 1, "custom run", null, null, null, List.of("reg-1")), 7L);
        assertThat(summary.status()).isEqualTo(RunStatus.COMPLETED.name());
        assertThat(summary.suiteId()).isEqualTo("custom-cases");
        assertThat(summary.suiteVersion()).isEqualTo(1);
        assertThat(summary.plannedTrials()).isEqualTo(1);
        assertThat(summary.counts().pass()).isEqualTo(1);
        assertThat(summary.gatePassed()).isTrue();

        RunDetail detail = service.getRunDetail(summary.id(), null);
        assertThat(detail.manifest().suiteId()).isEqualTo("custom-cases");
        assertThat(detail.manifest().suiteVersion()).isEqualTo(1);
        assertThat(detail.manifest().suiteHash()).hasSize(64)
                .isEqualTo(registry.find("custom-cases").orElseThrow().hash());
        assertThat(detail.manifest().caseIds()).containsExactly("reg-1");

        TrialDetail trial = service.getTrial(
                service.listTrials(summary.id(), 10, 0, null, null).get(0).id());
        assertThat(trial.evidence().evalCase().id()).isEqualTo("reg-1");

        List<SuiteSummary> suites = service.listSuites();
        SuiteSummary customSummary = suites.stream()
                .filter(s -> "custom-cases".equals(s.id())).findFirst().orElseThrow();
        assertThat(customSummary.customCaseCount()).isEqualTo(1);
        assertThat(customSummary.customCaseIds()).containsExactly("reg-1");
        assertThat(customSummary.source()).isEqualTo("custom");
        assertThat(customSummary.name()).isEqualTo("自定义回归用例");
        SuiteDetail customDetail = service.getSuite("custom-cases");
        assertThat(customDetail.customCaseCount()).isEqualTo(1);
        assertThat(customDetail.customCaseIds()).containsExactly("reg-1");

        RunDetail rescored = service.rescoreRun(summary.id());
        assertThat(rescored.metrics().passAt1()).isEqualTo(1.0);
        assertThat(rescored.gate().passed()).isTrue();

        // deleting the only custom case removes the synthetic suite
        assertThat(customMapper.deleteOne("custom-cases", "reg-1")).isEqualTo(1);
        assertThat(service.listSuites()).noneMatch(s -> "custom-cases".equals(s.id()));
        assertThatThrownBy(() -> service.startRun(new EvalRunRequest(
                "custom-cases", 1, null, null, null, null, null), 7L))
                .isInstanceOf(EvalError.NotFound.class);
    }

    @Test
    void startRunCanSelectCustomCaseMergedIntoExistingYamlSuite() throws Exception {
        Files.writeString(suiteDir.resolve("base-suite.yaml"), """
                id: base-suite
                version: 3
                name: Base Suite
                cases:
                  - id: yaml-1
                    version: 1
                    name: yaml case
                    input: {user_message: "yaml"}
                    assertions:
                      output_contains: ["NEVER"]
                """, StandardCharsets.UTF_8);
        registry.reload();
        putCustomCase("base-suite", "merged-1", "OK");
        EvalRunService service = syncService();

        RunSummary summary = service.startRun(new EvalRunRequest(
                "base-suite", 1, null, null, null, null, List.of("merged-1")), 7L);
        assertThat(summary.status()).isEqualTo(RunStatus.COMPLETED.name());
        assertThat(summary.suiteVersion()).isEqualTo(3);
        assertThat(summary.plannedTrials()).isEqualTo(1);
        assertThat(summary.counts().pass()).isEqualTo(1);
        assertThat(summary.gatePassed()).isTrue();
        assertThat(service.getRunDetail(summary.id(), null).manifest().suiteHash())
                .isEqualTo(registry.find("base-suite").orElseThrow().hash());

        SuiteDetail detail = service.getSuite("base-suite");
        assertThat(detail.version()).isEqualTo(3);
        assertThat(detail.customCaseCount()).isEqualTo(1);
        assertThat(detail.customCaseIds()).containsExactly("merged-1");
        assertThat(detail.cases()).extracting(EvalCase::id).containsExactly("yaml-1", "merged-1");
    }
}
