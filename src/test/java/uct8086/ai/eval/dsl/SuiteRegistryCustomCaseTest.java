package uct8086.ai.eval.dsl;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.EvalTestSupport;
import uct8086.ai.eval.InMemoryCustomCaseMapper;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalFixture;
import uct8086.ai.eval.model.EvalSuite;
import uct8086.ai.eval.persistence.EvalCustomCaseEntity;
import uct8086.ai.eval.persistence.EvalCustomCaseMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;

class SuiteRegistryCustomCaseTest {

    @TempDir
    Path suiteDir;

    private ObjectMapper mapper;
    private HarnessProperties props;
    private InMemoryCustomCaseMapper customMapper;
    private SuiteRegistry registry;

    @BeforeEach
    void setUp() throws Exception {
        mapper = EvalTestSupport.mapper();
        props = new HarnessProperties();
        props.getEval().setSuiteDir(suiteDir.toString());
        Files.writeString(suiteDir.resolve("s1.yaml"), """
                id: s1
                version: 2
                name: S1 Suite
                description: suite s1
                fixture:
                  memories:
                    - category: fact
                      content: "suite memory"
                  workspace_files:
                    "suite.txt": "suite"
                cases:
                  - id: y1
                    version: 1
                    name: yaml case
                    category: conversation
                    input: {user_message: "yaml question"}
                    assertions:
                      output_contains: ["OK"]
                """, StandardCharsets.UTF_8);
        customMapper = new InMemoryCustomCaseMapper();
        registry = new SuiteRegistry(props, mapper, customMapper);
    }

    private EvalCase customCase(String id) {
        return caseBuilder(id)
                .assertions(EvalTestSupport.assertions().outputContains("OK").build())
                .fixture(new EvalFixture(
                        List.of(new EvalFixture.MemoryFixture("fact", "case memory", "fact", 3)),
                        List.of(), List.of(), Map.of("case.txt", "case")))
                .build();
    }

    private EvalCustomCaseEntity row(String suiteId, String caseId, EvalCase caseDef,
                                     boolean enabled, int seconds) throws Exception {
        EvalCustomCaseEntity e = new EvalCustomCaseEntity();
        e.setSuiteId(suiteId);
        e.setCaseId(caseId);
        e.setVersion(1);
        e.setCaseJson(mapper.writeValueAsString(caseDef));
        e.setEnabled(enabled);
        e.setCreatedAt(LocalDateTime.of(2026, 1, 1, 0, 0, seconds));
        e.setUpdatedAt(LocalDateTime.of(2026, 1, 1, 0, 0, seconds));
        return e;
    }

    @Test
    void mergesCustomCasesIntoYamlSuiteAndRecomputesHashSourceAndMetadata() throws Exception {
        EvalSuite before = registry.find("s1").orElseThrow();
        assertThat(before.customCaseCount()).isZero();
        assertThat(before.customCaseIds()).isEmpty();
        assertThat(before.cases()).extracting(EvalCase::id).containsExactly("y1");

        customMapper.rawPut(row("s1", "c2", customCase("c2"), true, 1));
        customMapper.rawPut(row("s1", "c3", customCase("c3"), true, 2));

        EvalSuite merged = registry.find("s1").orElseThrow();
        assertThat(merged.cases()).extracting(EvalCase::id).containsExactly("y1", "c2", "c3");
        assertThat(merged.version()).isEqualTo(2);
        assertThat(merged.name()).isEqualTo("S1 Suite");
        assertThat(merged.valid()).isTrue();
        assertThat(merged.errors()).isEmpty();
        assertThat(merged.hash()).hasSize(64).isNotEqualTo(before.hash());
        assertThat(merged.source()).isEqualTo(before.source() + "+custom");
        assertThat(merged.customCaseCount()).isEqualTo(2);
        assertThat(merged.customCaseIds()).containsExactly("c2", "c3");

        // YAML suite fixture is merged as default into custom cases
        EvalCase mergedCustom = merged.cases().get(1);
        assertThat(mergedCustom.fixture().memories()).hasSize(2);
        assertThat(mergedCustom.fixture().workspaceFiles())
                .containsEntry("suite.txt", "suite")
                .containsEntry("case.txt", "case");

        // list() and require() expose the same merged suite and are deterministic
        assertThat(registry.list()).filteredOn(s -> s.id().equals("s1")).singleElement()
                .extracting(EvalSuite::hash).isEqualTo(merged.hash());
        assertThat(registry.require("s1").customCaseIds()).containsExactly("c2", "c3");
        SuiteRegistry another = new SuiteRegistry(props, mapper, customMapper);
        assertThat(another.find("s1").orElseThrow().hash()).isEqualTo(merged.hash());
    }

    @Test
    void yamlCaseIdsWinOverConflictingCustomRowsWithoutInvalidatingSuite() throws Exception {
        EvalSuite before = registry.find("s1").orElseThrow();
        customMapper.rawPut(row("s1", "y1", customCase("y1"), true, 1));

        EvalSuite merged = registry.find("s1").orElseThrow();
        assertThat(merged.cases()).extracting(EvalCase::id).containsExactly("y1");
        assertThat(merged.name()).isEqualTo(before.name());
        assertThat(merged.hash()).isEqualTo(before.hash());
        assertThat(merged.source()).isEqualTo(before.source());
        assertThat(merged.customCaseCount()).isZero();
        assertThat(merged.valid()).isTrue();
    }

    @Test
    void synthesizesCustomOnlySuitesWithDefaultGateAndReflectsAddsAndDeletes() throws Exception {
        customMapper.rawPut(row("custom-cases", "reg-1", customCase("reg-1"), true, 1));
        customMapper.rawPut(row("team-x", "team-1", customCase("team-1"), true, 2));

        EvalSuite customCases = registry.find("custom-cases").orElseThrow();
        assertThat(customCases.name()).isEqualTo("自定义回归用例");
        assertThat(customCases.source()).isEqualTo("custom");
        assertThat(customCases.version()).isEqualTo(1);
        assertThat(customCases.valid()).isTrue();
        assertThat(customCases.errors()).isEmpty();
        assertThat(customCases.gate().minCoverage()).isNull();
        assertThat(customCases.gate().apply(props.getEval().defaultGateConfig()).minCoverage())
                .isEqualTo(1.0);
        assertThat(customCases.cases()).extracting(EvalCase::id).containsExactly("reg-1");
        assertThat(customCases.customCaseCount()).isEqualTo(1);
        assertThat(customCases.customCaseIds()).containsExactly("reg-1");
        assertThat(customCases.hash()).hasSize(64);

        EvalSuite team = registry.find("team-x").orElseThrow();
        assertThat(team.name()).isEqualTo("team-x（自定义）");
        assertThat(team.source()).isEqualTo("custom");

        List<EvalSuite> suites = registry.list();
        assertThat(suites).extracting(EvalSuite::id).contains("custom-cases", "team-x", "s1");

        // deleting rows is visible on the next read without an explicit reload
        assertThat(customMapper.deleteOne("custom-cases", "reg-1")).isEqualTo(1);
        assertThat(registry.find("custom-cases")).isEmpty();
        assertThat(registry.find("team-x")).isPresent();

        // adding a new row is also immediately visible
        customMapper.rawPut(row("custom-cases", "reg-2", customCase("reg-2"), true, 3));
        assertThat(registry.find("custom-cases").orElseThrow().cases())
                .extracting(EvalCase::id).containsExactly("reg-2");
    }

    @Test
    void skipsMalformedAndDisabledRowsAndDegradesOnDbFailure() throws Exception {
        customMapper.rawPut(row("custom-cases", "good", customCase("good"), true, 1));
        EvalCustomCaseEntity broken = row("custom-cases", "broken", customCase("broken"), true, 2);
        broken.setCaseJson("{not-json");
        customMapper.rawPut(broken);
        customMapper.rawPut(row("custom-cases", "off", customCase("off"), false, 3));
        EvalCustomCaseEntity emptyJson = row("custom-cases", "empty-json", customCase("empty"), true, 4);
        emptyJson.setCaseJson("   ");
        customMapper.rawPut(emptyJson);
        customMapper.rawPut(row("custom-cases", "", customCase("blank-id"), true, 5));
        EvalCustomCaseEntity mismatch = row("custom-cases", "row-id", customCase("json-id"), true, 6);
        customMapper.rawPut(mismatch);
        EvalCustomCaseEntity blankSuite = row(" ", "blank-suite", customCase("blank-suite"), true, 7);
        customMapper.rawPut(blankSuite);

        EvalSuite custom = registry.find("custom-cases").orElseThrow();
        assertThat(custom.cases()).extracting(EvalCase::id).containsExactly("good");

        // DB exception degrades to YAML-only suites without throwing
        EvalCustomCaseMapper failing = Mockito.mock(EvalCustomCaseMapper.class);
        when(failing.findEnabled()).thenThrow(new RuntimeException("db down"));
        SuiteRegistry degraded = new SuiteRegistry(props, mapper, failing);
        List<EvalSuite> suites = degraded.list();
        assertThat(suites).extracting(EvalSuite::id).contains("s1", "conversation-understanding");
        assertThat(degraded.find("custom-cases")).isEmpty();
        assertThat(degraded.require("s1").valid()).isTrue();

        // missing suite still maps to NotFound
        assertThatThrownBy(() -> degraded.require("no-such-suite"))
                .isInstanceOf(EvalError.NotFound.class);
    }
}
