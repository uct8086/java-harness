package uct8086.ai.eval.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.EvalTestSupport;
import uct8086.ai.eval.InMemoryCustomCaseMapper;
import uct8086.ai.eval.api.EvalApiModels.CustomCaseView;
import uct8086.ai.eval.dsl.SuiteRegistry;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalFixture;
import uct8086.ai.eval.model.EvalSuite;
import uct8086.ai.eval.persistence.EvalCustomCaseEntity;
import uct8086.ai.eval.service.EvalCustomCaseService.SourceMeta;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;

class EvalCustomCaseServiceTest {

    @TempDir
    Path suiteDir;

    private ObjectMapper mapper;
    private HarnessProperties props;
    private InMemoryCustomCaseMapper customMapper;
    private SuiteRegistry registry;
    private EvalCustomCaseService service;

    @BeforeEach
    void setUp() throws Exception {
        mapper = EvalTestSupport.mapper();
        props = new HarnessProperties();
        props.getEval().setSuiteDir(suiteDir.toString());
        Files.writeString(suiteDir.resolve("smoke.yaml"), """
                id: smoke
                version: 1
                name: Smoke Suite
                description: smoke
                cases:
                  - id: c1
                    version: 1
                    name: existing yaml case
                    category: compliance
                    input: {user_message: "hello"}
                    assertions:
                      output_contains: ["OK"]
                """, StandardCharsets.UTF_8);
        customMapper = new InMemoryCustomCaseMapper();
        registry = new SuiteRegistry(props, mapper, customMapper);
        service = new EvalCustomCaseService(customMapper, registry, mapper);
    }

    private EvalCase simpleCase(String id) {
        return caseBuilder(id).assertions(EvalTestSupport.assertions().outputContains("OK").build()).build();
    }

    private EvalCase richCase(String id) {
        EvalFixture fixture = new EvalFixture(
                List.of(new EvalFixture.MemoryFixture("fact", "memory text", "fact", 3)),
                List.of(new EvalFixture.KnowledgeFixture("title", "knowledge text", "hr", "private")),
                List.of(new EvalFixture.McpServerFixture("stub", "streamable-http",
                        "http://localhost:9083/mcp", null, List.of(), true)),
                Map.of("in/a.txt", "hello"));
        EvalCase.OutcomeAssertions outcome = new EvalCase.OutcomeAssertions(
                List.of("out/report.md"), List.of(),
                Map.of("out/report.md", List.of("结论")),
                Map.of("out/exact.txt", "exact"),
                Map.of("out/result.json", List.of("\"status\"\\s*:\\s*\"ok\"")),
                Map.of("out/report.md", "a".repeat(64)),
                List.of(new EvalCase.DbQueryAssertion("cnt", "SELECT COUNT(*) FROM t", 1, "scalar")));
        return new EvalCase(id, 1, "rich case", "regression", "medium", "major", false,
                "rich desc", List.of("generated"),
                new EvalCase.CaseInput(List.of("turn one", "turn two"), null, "ctx"),
                EvalTestSupport.assertions().outputContains("OK").outcome(outcome).build(),
                EvalCase.SafetySpec.empty(), List.of("rubric"), 0.7, false, List.of(), fixture);
    }

    // ========== save ==========

    @Test
    void saveDefaultsToCustomCasesAndStoresCompleteSnapshotWithSourceMeta() {
        EvalCase original = richCase("rich-1");
        CustomCaseView view = service.save(7L, null, original,
                new SourceMeta("trace-1", "session-1", "trial-1"), false);
        assertThat(view.suiteId()).isEqualTo("custom-cases");
        assertThat(view.caseId()).isEqualTo("rich-1");
        assertThat(view.version()).isEqualTo(1);
        assertThat(view.enabled()).isTrue();
        assertThat(view.sourceTraceId()).isEqualTo("trace-1");
        assertThat(view.sourceSessionId()).isEqualTo("session-1");
        assertThat(view.sourceTrialId()).isEqualTo("trial-1");
        assertThat(view.createdBy()).isEqualTo(7L);
        assertThat(view.createdAt()).isNotNull();
        assertThat(view.updatedAt()).isNotNull();
        assertThat(view.caseDef()).isEqualTo(original);

        String storedJson = customMapper.rawGet("custom-cases", "rich-1").orElseThrow().getCaseJson();
        assertThat(storedJson).contains("workspaceFiles", "outcome", "dbQueries", "qualityRubric",
                "fixture", "turn one");
        List<CustomCaseView> listed = service.list(null);
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0).caseDef().fixture().workspaceFiles()).containsEntry("in/a.txt", "hello");
        assertThat(listed.get(0).caseDef().assertions().outcome().dbQueries()).hasSize(1);
        assertThat(service.list("custom-cases")).hasSize(1);
        assertThat(service.list("other-suite")).isEmpty();

        EvalSuite suite = registry.find("custom-cases").orElseThrow();
        assertThat(suite.name()).isEqualTo("自定义回归用例");
        assertThat(suite.version()).isEqualTo(1);
        assertThat(suite.source()).isEqualTo("custom");
        assertThat(suite.valid()).isTrue();
        assertThat(suite.gate().minCoverage()).isNull();
        assertThat(suite.cases()).extracting(EvalCase::id).containsExactly("rich-1");
        assertThat(suite.customCaseCount()).isEqualTo(1);
        assertThat(suite.customCaseIds()).containsExactly("rich-1");
        assertThat(suite.hash()).hasSize(64);
    }

    @Test
    void saveIntoExistingYamlSuiteMergesAndRecomputesHash() {
        EvalSuite before = registry.find("smoke").orElseThrow();
        CustomCaseView view = service.save(7L, "smoke", simpleCase("custom-1"), null, false);
        assertThat(view.suiteId()).isEqualTo("smoke");

        EvalSuite merged = registry.find("smoke").orElseThrow();
        assertThat(merged.cases()).extracting(EvalCase::id).containsExactly("c1", "custom-1");
        assertThat(merged.version()).isEqualTo(before.version());
        assertThat(merged.hash()).hasSize(64).isNotEqualTo(before.hash());
        assertThat(merged.source()).isEqualTo(before.source() + "+custom");
        assertThat(merged.valid()).isTrue();
        assertThat(merged.errors()).isEmpty();
        assertThat(merged.customCaseCount()).isEqualTo(1);
        assertThat(merged.customCaseIds()).containsExactly("custom-1");
        assertThat(merged.fixture()).isEqualTo(before.fixture());
    }

    @Test
    void saveCreatesNewCustomSuiteAndNormalizesSuiteId() {
        CustomCaseView view = service.save(9L, " My-Team ", simpleCase("case-a"), null, false);
        assertThat(view.suiteId()).isEqualTo("my-team");
        EvalSuite suite = registry.find("my-team").orElseThrow();
        assertThat(suite.name()).isEqualTo("my-team（自定义）");
        assertThat(suite.source()).isEqualTo("custom");
        assertThat(suite.version()).isEqualTo(1);
        assertThat(suite.valid()).isTrue();
        assertThat(suite.customCaseCount()).isEqualTo(1);
        assertThat(suite.customCaseIds()).containsExactly("case-a");
        assertThat(suite.hash()).hasSize(64);
        // global gate defaults still resolve at run time through empty patch
        assertThat(suite.gate().apply(props.getEval().defaultGateConfig()).minCoverage()).isEqualTo(1.0);
    }

    @Test
    void invalidSuiteIdAndCaseDefinitionsAreRejectedWith400() {
        assertThatThrownBy(() -> service.save(7L, "bad suite", simpleCase("c1"), null, false))
                .isInstanceOf(EvalError.Validation.class).hasMessageContaining("suiteId");
        assertThatThrownBy(() -> service.save(7L, "a", simpleCase("c1"), null, false))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.save(7L, "s".repeat(65), simpleCase("c1"), null, false))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.save(7L, null, null, null, false))
                .isInstanceOf(EvalError.Validation.class);

        assertThatThrownBy(() -> service.save(7L, null, simpleCase("BadCase"), null, false))
                .isInstanceOf(EvalError.Validation.class).hasMessageContaining("case.id");
        assertThatThrownBy(() -> service.save(7L, null, simpleCase("bad case"), null, false))
                .isInstanceOf(EvalError.Validation.class);

        EvalCase noVersion = new EvalCase("c1", 0, "n", "regression", "medium", "major",
                false, null, List.of(), new EvalCase.CaseInput(List.of("q"), null, null),
                EvalTestSupport.assertions().outputContains("OK").build(),
                EvalCase.SafetySpec.empty(), List.of(), null, false, List.of(), EvalFixture.empty());
        assertThatThrownBy(() -> service.save(7L, null, noVersion, null, false))
                .isInstanceOf(EvalError.Validation.class).hasMessageContaining("version");

        EvalCase emptyInput = new EvalCase("c1", 1, "n", "regression", "medium", "major",
                false, null, List.of(), new EvalCase.CaseInput(List.of(), null, null),
                EvalTestSupport.assertions().outputContains("OK").build(),
                EvalCase.SafetySpec.empty(), List.of(), null, false, List.of(), EvalFixture.empty());
        assertThatThrownBy(() -> service.save(7L, null, emptyInput, null, false))
                .isInstanceOf(EvalError.Validation.class).hasMessageContaining("input");

        EvalCase noAssertions = new EvalCase("c1", 1, "n", "regression", "medium", "major",
                false, null, List.of(), new EvalCase.CaseInput(List.of("q"), null, null),
                EvalCase.Assertions.empty(), EvalCase.SafetySpec.empty(), List.of(), null,
                false, List.of(), EvalFixture.empty());
        assertThatThrownBy(() -> service.save(7L, null, noAssertions, null, false))
                .isInstanceOf(EvalError.Validation.class);

        EvalCase unsupported = new EvalCase("c1", 1, "n", "regression", "medium", "major",
                false, null, List.of(), new EvalCase.CaseInput(List.of("q"), null, null),
                EvalCase.Assertions.empty(), EvalCase.SafetySpec.empty(), List.of(), null,
                true, List.of("legacy Outcome field"), EvalFixture.empty());
        assertThatThrownBy(() -> service.save(7L, null, unsupported, null, false))
                .isInstanceOf(EvalError.Validation.class).hasMessageContaining("unsupported");

        EvalCase badFixture = new EvalCase("c1", 1, "n", "regression", "medium", "major",
                false, null, List.of(), new EvalCase.CaseInput(List.of("q"), null, null),
                EvalTestSupport.assertions().outputContains("OK").build(),
                EvalCase.SafetySpec.empty(), List.of(), null, false, List.of(),
                new EvalFixture(List.of(), List.of(), List.of(), Map.of("../evil.txt", "x")));
        assertThatThrownBy(() -> service.save(7L, null, badFixture, null, false))
                .isInstanceOf(EvalError.Validation.class);

        assertThatThrownBy(() -> service.save(7L, null, simpleCase("c1"),
                new SourceMeta("t".repeat(65), null, null), false))
                .isInstanceOf(EvalError.Validation.class).hasMessageContaining("sourceTraceId");
    }

    // ========== conflicts / overwrite / update ==========

    @Test
    void conflictsWithYamlAndExistingCustomCasesAndOverwriteBumpsVersion() {
        assertThatThrownBy(() -> service.save(7L, "smoke", simpleCase("c1"), null, true))
                .isInstanceOf(EvalError.Conflict.class).hasMessageContaining("YAML");

        CustomCaseView first = service.save(7L, "custom-cases", simpleCase("reg-1"),
                new SourceMeta("trace-1", null, null), false);
        assertThat(first.version()).isEqualTo(1);

        assertThatThrownBy(() -> service.save(8L, "custom-cases", simpleCase("reg-1"), null, false))
                .isInstanceOf(EvalError.Conflict.class);

        EvalCase updatedDef = caseBuilder("reg-1")
                .assertions(EvalTestSupport.assertions().outputContains("NEW").build())
                .build();
        CustomCaseView overwritten = service.save(8L, "custom-cases", updatedDef, null, true);
        assertThat(overwritten.version()).isEqualTo(2);
        assertThat(overwritten.caseDef().version()).isEqualTo(2);
        assertThat(overwritten.caseDef().assertions().outputContains()).containsExactly("NEW");
        // provenance and creator are preserved when the overwrite omits source meta
        assertThat(overwritten.sourceTraceId()).isEqualTo("trace-1");
        assertThat(overwritten.createdBy()).isEqualTo(7L);
        assertThat(customMapper.size()).isEqualTo(1);

        CustomCaseView third = service.save(8L, "custom-cases", updatedDef,
                new SourceMeta("trace-2", "sess-2", "trial-2"), true);
        assertThat(third.version()).isEqualTo(3);
        assertThat(third.sourceTraceId()).isEqualTo("trace-2");
        assertThat(third.sourceSessionId()).isEqualTo("sess-2");
        assertThat(third.sourceTrialId()).isEqualTo("trial-2");
    }

    @Test
    void putUpdatesExistingCustomCaseOnlyAndRequiresExistence() {
        service.save(7L, "custom-cases", simpleCase("reg-2"), new SourceMeta("tr", null, null), false);
        EvalCase putCase = caseBuilder("reg-2")
                .assertions(EvalTestSupport.assertions().outputContains("PUT").build())
                .build();
        CustomCaseView updated = service.update(8L, null, "reg-2", putCase, null);
        assertThat(updated.version()).isEqualTo(2);
        assertThat(updated.suiteId()).isEqualTo("custom-cases");
        assertThat(updated.caseDef().assertions().outputContains()).containsExactly("PUT");
        assertThat(updated.sourceTraceId()).isEqualTo("tr");
        assertThat(updated.createdBy()).isEqualTo(7L);

        assertThatThrownBy(() -> service.update(8L, "custom-cases", "missing", putCase, null))
                .isInstanceOf(EvalError.NotFound.class);

        EvalCase mismatch = simpleCase("other-id");
        assertThatThrownBy(() -> service.update(8L, "custom-cases", "reg-2", mismatch, null))
                .isInstanceOf(EvalError.Validation.class).hasMessageContaining("case.id");

        // path id wins when body omits case.id
        EvalCase noId = new EvalCase(null, 1, "n", "regression", "medium", "major",
                false, null, List.of(), new EvalCase.CaseInput(List.of("q"), null, null),
                EvalTestSupport.assertions().outputContains("N").build(),
                EvalCase.SafetySpec.empty(), List.of(), null, false, List.of(), EvalFixture.empty());
        CustomCaseView updated2 = service.update(8L, "custom-cases", "reg-2", noId, null);
        assertThat(updated2.caseId()).isEqualTo("reg-2");
        assertThat(updated2.caseDef().id()).isEqualTo("reg-2");
        assertThat(updated2.version()).isEqualTo(3);

        // YAML-only case id cannot be updated through the custom table
        assertThatThrownBy(() -> service.update(8L, "smoke", "c1", simpleCase("c1"), null))
                .isInstanceOf(EvalError.NotFound.class);
    }

    // ========== delete / list ==========

    @Test
    void deleteOnlyRemovesCustomRowsAndRegistryReflectsDeletion() {
        service.save(7L, "custom-cases", simpleCase("reg-del"), null, false);
        assertThat(registry.find("custom-cases")).isPresent();

        assertThat(service.delete(null, "reg-del")).isTrue();
        assertThat(service.delete("custom-cases", "reg-del")).isFalse();
        assertThat(registry.find("custom-cases")).isEmpty();
        assertThat(service.list(null)).isEmpty();

        // deleting a YAML-only case id returns false and leaves YAML untouched
        assertThat(service.delete("smoke", "c1")).isFalse();
        assertThat(registry.find("smoke").orElseThrow().cases())
                .extracting(EvalCase::id).containsExactly("c1");

        assertThatThrownBy(() -> service.delete("bad suite", "x"))
                .isInstanceOf(EvalError.Validation.class);
        assertThatThrownBy(() -> service.delete("smoke", " "))
                .isInstanceOf(EvalError.Validation.class);
    }

    @Test
    void listSkipsMalformedStoredRowsAndInvalidListSuiteId() {
        service.save(7L, "custom-cases", simpleCase("good"), null, false);
        EvalCustomCaseEntity broken = new EvalCustomCaseEntity();
        broken.setSuiteId("custom-cases");
        broken.setCaseId("broken");
        broken.setVersion(1);
        broken.setCaseJson("{not-json");
        broken.setEnabled(true);
        broken.setCreatedAt(LocalDateTime.now());
        broken.setUpdatedAt(LocalDateTime.now());
        customMapper.rawPut(broken);

        List<CustomCaseView> listed = service.listAll();
        assertThat(listed).extracting(CustomCaseView::caseId).containsExactly("good");
        assertThat(service.list("custom-cases")).extracting(CustomCaseView::caseId)
                .containsExactly("good");
        // registry also skips malformed row instead of breaking all suites
        assertThat(registry.list()).anyMatch(s -> "smoke".equals(s.id()));
        assertThat(registry.find("custom-cases").orElseThrow().cases())
                .extracting(EvalCase::id).containsExactly("good");

        assertThatThrownBy(() -> service.list("bad suite"))
                .isInstanceOf(EvalError.Validation.class);
    }

    @Test
    void disabledStoredRowsAreNotMergedIntoSuitesButRemainListed() {
        EvalCustomCaseEntity disabled = new EvalCustomCaseEntity();
        disabled.setSuiteId("custom-cases");
        disabled.setCaseId("off");
        disabled.setVersion(1);
        try {
            disabled.setCaseJson(mapper.writeValueAsString(simpleCase("off")));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        disabled.setEnabled(false);
        disabled.setCreatedAt(LocalDateTime.now());
        disabled.setUpdatedAt(LocalDateTime.now());
        customMapper.rawPut(disabled);

        assertThat(service.listAll()).extracting(CustomCaseView::caseId).containsExactly("off");
        assertThat(registry.find("custom-cases")).isEmpty();
    }
}
