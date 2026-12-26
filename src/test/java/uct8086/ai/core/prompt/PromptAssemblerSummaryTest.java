package uct8086.ai.core.prompt;

import org.junit.jupiter.api.Test;
import uct8086.ai.core.context.ContextSummaryRenderer;
import uct8086.ai.core.context.SessionSummary;
import uct8086.ai.core.tool.ToolRegistry;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class PromptAssemblerSummaryTest {

    private static final String SUMMARY_JSON = """
            {"goal":"确认年假","confirmedFacts":["年假12.5天"],
             "constraints":["2027年1月18号前有效"],
             "permissions":["审批权限仅限部门经理"],
             "entities":["星巴克"],"decisions":["按制度执行"],
             "toolResults":[{"tool":"knowledge_search","summary":"命中制度","reference":"artifact:doc#1"}],
             "openQuestions":["积分假怎么申请"],"pinnedFacts":["12.5天","部门经理"]}
            """;

    @Test
    void summarySectionContainsAllRenderedFieldsAndNote() {
        PromptAssembler assembler = new PromptAssembler(mock(ToolRegistry.class));
        SessionSummary summary = new SessionSummary(1L, 7L, "s1", 3, 21L,
                ContextSummaryRenderer.renderFromStorage(SUMMARY_JSON, null, 3000),
                SUMMARY_JSON, "[\"12.5天\",\"部门经理\"]", 50, 5,
                "deepseek-flash", "v1", 20L, LocalDateTime.now());

        String section = assembler.buildConversationSummarySection(summary, 2000);

        assertThat(section)
                .contains("Conversation Summary")
                .contains("covers up to message #21")
                .contains("version v3")
                .contains("Goal: 确认年假")
                .contains("Pinned critical facts")
                .contains("12.5天")
                .contains("2027年1月18号前有效")
                .contains("审批权限仅限部门经理")
                .contains("星巴克")
                .contains("按制度执行")
                .contains("knowledge_search")
                .contains("artifact:doc#1")
                .contains("积分假怎么申请")
                .contains("不要编造摘要中未出现的事实");
    }

    @Test
    void baseSystemPromptStillContainsSafetyRulesAndToolDescriptionsWhenSummaryInjected() {
        ToolRegistry registry = mock(ToolRegistry.class);
        PromptAssembler assembler = new PromptAssembler(registry);
        String base = assembler.buildSystemPrompt(null);
        SessionSummary summary = new SessionSummary(1L, 7L, "s1", 1, 5L,
                ContextSummaryRenderer.renderFromStorage(SUMMARY_JSON, null, 3000),
                SUMMARY_JSON, null, 10, 1, "deepseek-flash", "v1", 1L,
                LocalDateTime.now());
        String combined = base + "\n\n" + assembler.buildConversationSummarySection(summary, 2000);

        assertThat(combined)
                .contains("You are an AI agent powered by the UCT8086")
                .contains("Safety Guidelines")
                .contains("Respect permission modes")
                .contains("Conversation Summary");
    }
}
