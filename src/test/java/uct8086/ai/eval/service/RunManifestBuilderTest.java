package uct8086.ai.eval.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.prompt.PromptAssembler;
import uct8086.ai.core.tool.HarnessTool;
import uct8086.ai.core.tool.ToolRegistry;
import uct8086.ai.eval.EvalTestSupport;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalFixture;
import uct8086.ai.eval.model.EvalRunOverrides;
import uct8086.ai.eval.model.EvalSuite;
import uct8086.ai.eval.model.GateConfig;
import uct8086.ai.eval.model.GateConfigPatch;
import uct8086.ai.eval.model.GraderDescriptor;
import uct8086.ai.eval.model.RunManifest;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** P2-A: RunManifest prompt/tool fingerprints, override recording and JSON back-compat. */
class RunManifestBuilderTest {

    private static HarnessTool tool(String name, String description, String schema) {
        HarnessTool t = mock(HarnessTool.class);
        when(t.getName()).thenReturn(name);
        when(t.getDescription()).thenReturn(description);
        when(t.getCategory()).thenReturn(ToolCategory.FILE_IO);
        when(t.isReadOnly()).thenReturn(true);
        when(t.inputSchema()).thenReturn(schema);
        when(t.toDescriptor()).thenReturn(
                new uct8086.ai.common.model.ToolDescriptor(name, description, ToolCategory.FILE_IO, true));
        when(t.execute(org.mockito.ArgumentMatchers.anyMap(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(ToolResult.success("ok"));
        return t;
    }

    private static EvalSuite suite(EvalCase c) {
        return new EvalSuite("s", 1, "Suite", "desc", GateConfigPatch.empty(), List.of(c),
                "hash-s", true, List.of(), "test", EvalFixture.empty());
    }

    private static EvalCase caseDef() {
        return EvalTestSupport.caseBuilder("c1").build();
    }

    private static RunManifest build(RunManifestBuilder builder, EvalRunOverrides overrides) {
        return builder.build(suite(caseDef()), List.of(caseDef()), 1, 1,
                GateConfig.defaults(1.0, 0, true, 3), 7L, 7L, Instant.parse("2026-01-02T03:04:05Z"),
                List.of(new GraderDescriptor("output", "output-v1")), overrides);
    }

    @Test
    void fingerprintsAreDeterministicAndSensitiveToChanges() {
        HarnessProperties properties = new HarnessProperties();
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool("alpha", "alpha desc", "{\"type\":\"object\"}"));
        registry.register(tool("beta", "beta desc", "{\"type\":\"object\",\"properties\":{}}"));
        PromptAssembler assembler = new PromptAssembler(registry);
        RunManifestBuilder builder = new RunManifestBuilder(properties, new MockEnvironment(),
                assembler, registry, null);

        RunManifest first = build(builder, EvalRunOverrides.empty());
        RunManifest second = build(builder, EvalRunOverrides.empty());

        assertThat(first.systemPromptHash()).hasSize(64);
        assertThat(first.toolSchemasHash()).hasSize(64);
        assertThat(first.systemPromptHash()).isEqualTo(second.systemPromptHash());
        assertThat(first.toolSchemasHash()).isEqualTo(second.toolSchemasHash());
        assertThat(first.systemPromptHash())
                .isEqualTo(assembler.baseSystemPromptHash(java.util.Set.of()));

        // Description/schema change -> tool hash changes; static prompt skeleton also lists tools.
        ToolRegistry changedRegistry = new ToolRegistry();
        changedRegistry.register(tool("beta", "beta desc", "{\"type\":\"object\",\"properties\":{}}"));
        changedRegistry.register(tool("alpha", "alpha changed", "{\"type\":\"object\"}"));
        RunManifestBuilder changedBuilder = new RunManifestBuilder(properties, new MockEnvironment(),
                new PromptAssembler(changedRegistry), changedRegistry, null);
        RunManifest changed = build(changedBuilder, EvalRunOverrides.empty());
        assertThat(changed.toolSchemasHash()).isNotEqualTo(first.toolSchemasHash());
        assertThat(changed.systemPromptHash()).isNotEqualTo(first.systemPromptHash());

        // Registration order alone must not change hashes.
        ToolRegistry reordered = new ToolRegistry();
        reordered.register(tool("alpha", "alpha desc", "{\"type\":\"object\"}"));
        reordered.register(tool("beta", "beta desc", "{\"type\":\"object\",\"properties\":{}}"));
        // alpha/beta registration order differs from original (alpha first there too), compare with reversed:
        ToolRegistry reversed = new ToolRegistry();
        reversed.register(tool("beta", "beta desc", "{\"type\":\"object\",\"properties\":{}}"));
        reversed.register(tool("alpha", "alpha desc", "{\"type\":\"object\"}"));
        assertThat(reversed.toolSchemasHash()).isEqualTo(registry.toolSchemasHash());
        assertThat(new PromptAssembler(reordered).baseSystemPromptHash(java.util.Set.of()))
                .isEqualTo(first.systemPromptHash());
    }

    @Test
    void overridesAreRecordedAsEffectiveValuesAndSuffixIsRedactedAndHashed() {
        HarnessProperties properties = new HarnessProperties();
        properties.setModel("configured-model");
        properties.setTemperature(0.7);
        properties.getEval().setJudgeModel("configured-judge");
        ToolRegistry registry = new ToolRegistry();
        PromptAssembler assembler = new PromptAssembler(registry);
        RunManifestBuilder builder = new RunManifestBuilder(properties, new MockEnvironment(),
                assembler, registry, null);

        RunManifest defaultManifest = build(builder, EvalRunOverrides.empty());
        assertThat(defaultManifest.agentModel()).isEqualTo("configured-model");
        assertThat(defaultManifest.judgeModel()).isEqualTo("configured-judge");
        assertThat(defaultManifest.temperature()).isEqualTo(0.7);
        assertThat(defaultManifest.promptVariant()).isNull();
        assertThat(defaultManifest.systemPromptSuffix()).isNull();
        Map<?, ?> defaultEval = (Map<?, ?>) defaultManifest.configSnapshot().get("eval");
        assertThat(defaultEval.get("judgeModelSource")).isEqualTo("configured");

        RunManifest overridden = build(builder, new EvalRunOverrides(
                "override-model", "override-judge", 0.25,
                "  Always cite sources.\u0007\napi_key=sk-1234567890abcdef  ",
                "pe-v1", "variant-a"));
        assertThat(overridden.agentModel()).isEqualTo("override-model");
        assertThat(overridden.judgeModel()).isEqualTo("override-judge");
        assertThat(overridden.temperature()).isEqualTo(0.25);
        assertThat(overridden.promptVariant()).isEqualTo("pe-v1");
        assertThat(overridden.systemPromptSuffix())
                .startsWith("Always cite sources.")
                .doesNotContain("sk-1234567890abcdef")
                .contains("[SECRET]");
        assertThat(overridden.systemPromptSuffixHash()).hasSize(64);
        assertThat(overridden.systemPromptHash()).hasSize(64);
        assertThat(overridden.toolSchemasHash()).hasSize(64);
        Map<?, ?> evalSnapshot = (Map<?, ?>) overridden.configSnapshot().get("eval");
        assertThat(evalSnapshot.get("judgeModelSource")).isEqualTo("run-override");
        assertThat(evalSnapshot.get("judgeModel")).isEqualTo("override-judge");
    }

    @Test
    void oldManifestJsonWithoutFingerprintFieldsDeserializesWithNulls() throws Exception {
        ObjectMapper mapper = EvalTestSupport.mapper();
        RunManifest manifest = build(new RunManifestBuilder(new HarnessProperties(), new MockEnvironment()),
                EvalRunOverrides.empty());
        ObjectNode node = (ObjectNode) mapper.readTree(mapper.writeValueAsString(manifest));
        node.remove(List.of("systemPromptHash", "toolSchemasHash", "promptVariant",
                "systemPromptSuffix", "systemPromptSuffixHash"));
        JsonNode old = node;
        RunManifest parsed = mapper.treeToValue(old, RunManifest.class);
        assertThat(parsed.agentModel()).isEqualTo(manifest.agentModel());
        assertThat(parsed.systemPromptHash()).isNull();
        assertThat(parsed.toolSchemasHash()).isNull();
        assertThat(parsed.promptVariant()).isNull();
        assertThat(parsed.systemPromptSuffix()).isNull();
        assertThat(parsed.systemPromptSuffixHash()).isNull();
    }
}
