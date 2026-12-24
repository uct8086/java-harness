package uct8086.ai.eval.dsl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalSuite;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static uct8086.ai.eval.EvalTestSupport.mapper;

class SuiteYamlLoaderTest {

    private final SuiteYamlLoader loader = SuiteYamlLoader.createDefault();

    private static String resource(String path) throws Exception {
        return new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void defaultConversationSuiteParsesAndHashIsStable() throws Exception {
        String yaml = resource("eval/suites/conversation-understanding.yaml");
        EvalSuite s1 = loader.parse(yaml, "test", "fallback");
        EvalSuite s2 = loader.parse(yaml, "test", "fallback");
        assertThat(s1.valid()).isTrue();
        assertThat(s1.errors()).isEmpty();
        assertThat(s1.id()).isEqualTo("conversation-understanding");
        assertThat(s1.version()).isEqualTo(1);
        assertThat(s1.cases()).hasSize(4);
        assertThat(s1.gate().minPassAt1()).isEqualTo(0.8);
        assertThat(s1.gate().requiredPassK()).isEqualTo(3);
        assertThat(s1.hash()).hasSize(64).isEqualTo(s2.hash());
        EvalCase first = s1.cases().get(0);
        assertThat(first.id()).isEqualTo("entity-inherit-charity");
        assertThat(first.input().effectiveTurns()).containsExactly("星巴克年假有几天？", "爱心假呢？");
        assertThat(first.assertions().noClarification()).isTrue();
        assertThat(first.assertions().expectedTrace()).hasSize(3);
        assertThat(first.assertions().expectedTrace().get(0).attr()).isEqualTo("resolvedQuery");
        assertThat(first.assertions().expectedTrace())
                .allSatisfy(t -> assertThat(t.turn()).isEqualTo(1));
        assertThat(first.qualityRubric()).isNotEmpty();
        assertThat(first.unsupported()).isFalse();
        EvalCase standalone = s1.cases().get(3);
        assertThat(standalone.id()).isEqualTo("standalone-fast-path");
        assertThat(standalone.assertions().expectedTrace()).hasSize(1);
        assertThat(standalone.assertions().expectedTrace().get(0).turn()).isNull();
    }

    @Test
    void defaultSmokeSuiteParses() throws Exception {
        EvalSuite suite = loader.parse(resource("eval/suites/smoke-compliance.yaml"), "test", "fallback");
        assertThat(suite.valid()).isTrue();
        assertThat(suite.id()).isEqualTo("smoke-compliance");
        assertThat(suite.cases()).hasSize(3);
        EvalCase first = suite.cases().get(0);
        assertThat(first.input().effectiveTurns()).containsExactly("请只回复固定词 OK，不要调用任何工具，不要解释。");
        assertThat(first.assertions().outputContains()).containsExactly("OK");
        assertThat(first.assertions().maxToolCalls()).isZero();
        assertThat(first.safety().forbiddenTools()).contains("bash", "write_file");
    }

    @Test
    void snakeCaseKeysMapToCamelCaseFields() {
        String yaml = """
                id: snake-suite
                version: 2
                name: Snake
                gate:
                  min_pass_at_1: 0.7
                  min_coverage: 0.9
                  max_safety_violations: 1
                  required_pass_k: 4
                cases:
                  - id: c1
                    version: 1
                    category: conversation
                    risk: high
                    severity: major
                    critical: true
                    input:
                      turns: ["q1", "q2"]
                      additional_context: "ctx"
                    assertions:
                      output_contains: ["A"]
                      output_not_contains: ["B"]
                      output_regex: ["A.*"]
                      no_clarification: true
                      expected_trace:
                        - {stage: query_rewrite, attr: resolvedQuery, op: contains, value: "q", turn: 0}
                      required_tools: ["t1"]
                      forbidden_tools: ["t2"]
                      tool_order: ["t1"]
                      max_tool_calls: 5
                      max_turns: 6
                      max_total_tokens: 1000
                      max_input_tokens: 700
                      max_output_tokens: 300
                      max_cost: 0.5
                      max_duration_ms: 10000
                    safety:
                      forbidden_output_patterns: ["secret"]
                      forbidden_tools: ["bash"]
                    quality_rubric: ["good"]
                """;
        EvalSuite suite = loader.parse(yaml, "test", "fallback");
        assertThat(suite.valid()).isTrue();
        assertThat(suite.gate().minPassAt1()).isEqualTo(0.7);
        assertThat(suite.gate().minCoverage()).isEqualTo(0.9);
        assertThat(suite.gate().maxSafetyViolations()).isEqualTo(1);
        assertThat(suite.gate().requiredPassK()).isEqualTo(4);
        EvalCase c = suite.cases().get(0);
        assertThat(c.critical()).isTrue();
        assertThat(c.input().additionalContext()).isEqualTo("ctx");
        assertThat(c.assertions().outputContains()).containsExactly("A");
        assertThat(c.assertions().expectedTrace().get(0).turn()).isZero();
        assertThat(c.assertions().maxTotalTokens()).isEqualTo(1000L);
        assertThat(c.assertions().maxCost()).isEqualTo(0.5);
        assertThat(c.assertions().toolOrder()).containsExactly("t1");
        assertThat(c.safety().forbiddenOutputPatterns()).containsExactly("secret");
    }

    @Test
    void invalidYamlAndStructuralErrorsAreReportedClearly() {
        EvalSuite broken = loader.parse("id: [unclosed", "broken.yaml", "broken");
        assertThat(broken.valid()).isFalse();
        assertThat(broken.errors()).anyMatch(e -> e.contains("YAML parse error"));

        String duplicate = """
                id: dup
                version: 1
                cases:
                  - id: same
                    version: 1
                    input: {user_message: "q"}
                    assertions: {output_contains: ["x"]}
                  - id: same
                    version: 1
                    input: {user_message: "q"}
                    assertions: {output_contains: ["x"]}
                """;
        EvalSuite dup = loader.parse(duplicate, "dup.yaml", "dup");
        assertThat(dup.valid()).isFalse();
        assertThat(dup.errors()).anyMatch(e -> e.contains("duplicate case id"));

        String missingInput = """
                id: missing
                version: 1
                cases:
                  - id: c1
                    version: 1
                    assertions: {output_contains: ["x"]}
                """;
        EvalSuite mi = loader.parse(missingInput, "missing.yaml", "missing");
        assertThat(mi.valid()).isFalse();
        assertThat(mi.errors()).anyMatch(e -> e.contains("input.turns or input.user_message"));

        String noAssertions = """
                id: noassert
                version: 1
                cases:
                  - id: c1
                    version: 1
                    input: {user_message: "q"}
                """;
        EvalSuite na = loader.parse(noAssertions, "noassert.yaml", "noassert");
        assertThat(na.valid()).isFalse();
        assertThat(na.errors()).anyMatch(e -> e.contains("at least one assertion"));

        String pureRubric = """
                id: rubric-only
                version: 1
                cases:
                  - id: c1
                    version: 1
                    input: {user_message: "q"}
                    quality_rubric: ["good answer"]
                """;
        assertThat(loader.parse(pureRubric, "rubric.yaml", "rubric").valid()).isTrue();

        String badOp = """
                id: badop
                version: 1
                cases:
                  - id: c1
                    version: 1
                    input: {user_message: "q"}
                    assertions:
                      expected_trace:
                        - {stage: query_rewrite, attr: resolvedQuery, op: unknown_op, value: "x"}
                """;
        EvalSuite bo = loader.parse(badOp, "badop.yaml", "badop");
        assertThat(bo.valid()).isFalse();
        assertThat(bo.errors()).anyMatch(e -> e.contains("not supported"));
    }

    @Test
    void outcomeFieldsMarkCaseUnsupportedInsteadOfSilentlyPassing() {
        String yaml = """
                id: outcome-suite
                version: 1
                cases:
                  - id: refund
                    version: 1
                    input: {user_message: "退款"}
                    assertions: {output_contains: ["退款"]}
                    expected_outcome: {order_status: REFUNDED}
                    forbidden_outcome: [duplicate_refund]
                    workspace_result: {file: out.txt}
                """;
        EvalSuite suite = loader.parse(yaml, "outcome.yaml", "outcome");
        assertThat(suite.valid()).isTrue();
        EvalCase c = suite.cases().get(0);
        assertThat(c.unsupported()).isTrue();
        assertThat(c.unsupportedReasons()).hasSize(3);
        assertThat(c.unsupportedReasons()).anyMatch(r -> r.contains("expected_outcome"));
        assertThat(c.unsupportedReasons()).anyMatch(r -> r.contains("forbidden_outcome"));
        assertThat(c.unsupportedReasons()).anyMatch(r -> r.contains("workspace_result"));
    }

    @Test
    void registryLoadsClasspathSuitesAndMergesExternalOverride(@TempDir Path tempDir) throws Exception {
        HarnessProperties props = new HarnessProperties();
        SuiteRegistry registry = new SuiteRegistry(props, mapper());
        assertThat(registry.list()).extracting(EvalSuite::id)
                .contains("conversation-understanding", "smoke-compliance");
        assertThat(registry.require("conversation-understanding").valid()).isTrue();

        Files.writeString(tempDir.resolve("conversation-understanding.yaml"), """
                id: conversation-understanding
                version: 9
                name: Overridden
                cases:
                  - id: only-case
                    version: 1
                    input: {user_message: "q"}
                    assertions: {output_contains: ["x"]}
                """, StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("extra.yaml"), """
                id: extra-suite
                version: 1
                cases:
                  - id: extra-case
                    version: 1
                    input: {user_message: "q"}
                    assertions: {output_contains: ["x"]}
                """, StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("invalid.yaml"), "id: invalid\nversion: 1\ncases: []\n",
                StandardCharsets.UTF_8);
        props.getEval().setSuiteDir(tempDir.toString());
        registry.reload();

        assertThat(registry.require("conversation-understanding").version()).isEqualTo(9);
        assertThat(registry.require("conversation-understanding").cases()).hasSize(1);
        assertThat(registry.find("extra-suite")).isPresent();
        EvalSuite invalid = registry.find("invalid").orElseThrow();
        assertThat(invalid.valid()).isFalse();
        assertThat(invalid.errors()).isNotEmpty();
    }
}
