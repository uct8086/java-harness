package uct8086.ai.core.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ContextSummaryParserTest {

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();

    private static final String FULL_JSON = """
            {
              "goal": "确认年假规则",
              "confirmedFacts": ["年假12.5天"],
              "constraints": ["2027年1月18号前有效"],
              "permissions": ["审批权限仅限部门经理"],
              "entities": ["星巴克"],
              "decisions": ["按公司制度执行"],
              "toolResults": [
                {"tool": "knowledge_search", "summary": "命中制度文档", "reference": "artifact:doc#1"}
              ],
              "openQuestions": ["积分兑换假期如何申请？"],
              "pinnedFacts": ["12.5天", "2027年1月18号", "部门经理"]
            }
            """;

    @Test
    void parsesFullSchemaIncludingFencedJsonAndProse() throws Exception {
        ContextSummary summary = ContextSummaryParser.parseResponse(
                "好的，结果如下：\n```json\n" + FULL_JSON + "\n```\n请查收", MAPPER, 20, 400);

        assertThat(summary.goal()).isEqualTo("确认年假规则");
        assertThat(summary.confirmedFacts()).containsExactly("年假12.5天");
        assertThat(summary.constraints()).containsExactly("2027年1月18号前有效");
        assertThat(summary.permissions()).containsExactly("审批权限仅限部门经理");
        assertThat(summary.entities()).containsExactly("星巴克");
        assertThat(summary.decisions()).containsExactly("按公司制度执行");
        assertThat(summary.toolResults()).hasSize(1);
        assertThat(summary.toolResults().get(0).tool()).isEqualTo("knowledge_search");
        assertThat(summary.toolResults().get(0).reference()).isEqualTo("artifact:doc#1");
        assertThat(summary.openQuestions()).containsExactly("积分兑换假期如何申请？");
        assertThat(summary.pinnedFacts()).containsExactly("12.5天", "2027年1月18号", "部门经理");
        assertThat(summary.isEmpty()).isFalse();
    }

    @Test
    void missingArraysDefaultToEmpty() throws Exception {
        ContextSummary summary = ContextSummaryParser.parseResponse(
                "{\"goal\":\"g\", \"pinnedFacts\":[\"x\"]}", MAPPER, 20, 400);
        assertThat(summary.confirmedFacts()).isEmpty();
        assertThat(summary.toolResults()).isEmpty();
        assertThat(summary.pinnedFacts()).containsExactly("x");
    }

    @Test
    void rejectsInvalidRootEmptySummaryWrongTypesAndLimits() {
        assertReason("", "empty_response");
        assertReason("not json at all", "invalid_json");
        assertReason("{\"goal\":\"g\",\"confirmedFacts\":\"not-array\"}", "invalid_field_type");
        assertReason("{\"goal\":123}", "invalid_field_type");
        assertReason("{\"confirmedFacts\":[{\"x\":1}]}", "invalid_field_type");
        assertReason("{\"toolResults\":[{\"tool\":\"t\"}]}", "invalid_field_type");
        assertReason("{}", "empty_summary");
        assertReason("{\"goal\":\"" + "x".repeat(30) + "\"}", "schema_limit_exceeded");
        assertReason("{\"confirmedFacts\":[\"a\",\"b\",\"c\"]}", "schema_limit_exceeded");
    }

    private static void assertReason(String response, String reason) {
        assertThatThrownBy(() -> ContextSummaryParser.parseResponse(response, MAPPER, 2, 10))
                .isInstanceOf(ContextSummaryFormatException.class)
                .satisfies(e -> assertThat(((ContextSummaryFormatException) e).reason())
                        .isEqualTo(reason));
    }

    @Test
    void lenientParseReturnsNullForBrokenStorageJson() {
        assertThat(ContextSummaryParser.parseLenient(MAPPER, "not-json")).isNull();
        ContextSummary parsed = ContextSummaryParser.parseLenient(MAPPER, FULL_JSON);
        assertThat(parsed).isNotNull();
        assertThat(parsed.pinnedFacts()).contains("12.5天");
    }

    @Test
    void rendererRendersFieldsPinnedFirstAndRespectsMaxChars() {
        ContextSummary summary = ContextSummaryParser.parseLenient(MAPPER, FULL_JSON);
        String body = ContextSummaryRenderer.render(summary, 2000);
        assertThat(body)
                .contains("Goal: 确认年假规则")
                .contains("Pinned critical facts:")
                .contains("- 12.5天")
                .contains("Confirmed facts:")
                .contains("Constraints:")
                .contains("Permissions:")
                .contains("Entities:")
                .contains("Decisions:")
                .contains("Tool results:")
                .contains("[ref: artifact:doc#1]")
                .contains("Open questions:");
        assertThat(body.indexOf("Pinned critical facts"))
                .isLessThan(body.indexOf("Confirmed facts"));
        assertThat(ContextSummaryRenderer.render(summary, 50)).hasSizeLessThanOrEqualTo(50);
    }

    @Test
    void conversationSummarySectionHasHeaderCheckpointNoteAndCharCap() {
        ContextSummary summary = ContextSummaryParser.parseLenient(MAPPER, FULL_JSON);
        String text = ContextSummaryRenderer.render(summary, 3000);
        SessionSummary row = new SessionSummary(
                1L, 7L, "s1", 2, 42L, text, FULL_JSON,
                "[\"12.5天\",\"2027年1月18号\",\"部门经理\"]",
                TokenEstimator.estimate(text), 4, "deepseek-flash", "v1", 12L,
                LocalDateTime.now());

        String block = ContextSummaryRenderer.buildConversationSummarySection(row, 3000);
        assertThat(block)
                .contains("Conversation Summary")
                .contains("covers up to message #42")
                .contains("version v2")
                .contains("Pinned critical facts")
                .contains("12.5天")
                .contains("不要编造摘要中未出现的事实")
                .contains("End Conversation Summary");
        assertThat(block.length()).isLessThanOrEqualTo(3000);

        String capped = ContextSummaryRenderer.buildConversationSummarySection(row, 600);
        assertThat(capped.length()).isLessThanOrEqualTo(600);
    }

    @Test
    void sectionFallsBackToJsonWhenStoredTextBlank() {
        SessionSummary row = new SessionSummary(
                1L, 7L, "s1", 1, 9L, "", FULL_JSON, null, 10, 2,
                "deepseek-flash", "v1", 5L, LocalDateTime.now());
        String block = ContextSummaryRenderer.buildConversationSummarySection(row, 2000);
        assertThat(block).contains("Goal: 确认年假规则").contains("covers up to message #9");
    }
}
