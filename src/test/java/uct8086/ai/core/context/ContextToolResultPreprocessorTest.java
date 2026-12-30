package uct8086.ai.core.context;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.persistence.MessageEntity;

class ContextToolResultPreprocessorTest {

    private static HarnessProperties.ContextCompression config() {
        HarnessProperties.ContextCompression cfg = new HarnessProperties().getContextCompression();
        cfg.setKeepRecentMessages(2);
        cfg.setPreLayerEnabled(true);
        cfg.setPreLayerMinToolChars(100);
        cfg.setPreLayerFoldMaxChars(400);
        cfg.setPreLayerClearWindowMessages(2);
        cfg.setPreLayerMaxPreservedFacts(5);
        cfg.setPreLayerPlaceholderMaxChars(500);
        cfg.setRedactEnabled(true);
        return cfg;
    }

    private static MessageEntity msg(long id, String role, String content) {
        MessageEntity e = new MessageEntity();
        e.setId(id);
        e.setUserId(7L);
        e.setSessionId("s1");
        e.setRole(role);
        e.setContent(content);
        e.setCreatedAt(LocalDateTime.now());
        return e;
    }

    private static MessageEntity tool(long id, String content, String toolCallId) {
        MessageEntity e = msg(id, "TOOL", content);
        e.setToolCallId(toolCallId);
        return e;
    }

    private static MessageEntity assistantWithToolCall(long id, String callId, String toolName) {
        MessageEntity e = msg(id, "ASSISTANT", "calling " + toolName);
        e.setToolCallsJson("[{\"id\":\"" + callId + "\",\"name\":\"" + toolName
                + "\",\"arguments\":\"{}\"}]");
        return e;
    }

    @Test
    void clearsOldToolResultFoldsRecentLargeToolResultKeepsProtectedTailAndPointers() {
        String oldContent = "年假12.5天。审批权限仅限部门经理。2027年1月18号前有效。" + "旧".repeat(400);
        String recentLarge = "报销规则：差旅餐补每天80元，2026年12月31日前执行；"
                + "财务审批权限仅限财务经理。" + "新".repeat(500);
        String protectedContent = "受保护".repeat(300);
        MessageEntity oldTool = tool(4, oldContent, "call_1");
        MessageEntity recentTool = tool(7, recentLarge, "call_2");
        MessageEntity protectedTool = tool(9, protectedContent, "call_2");
        MessageEntity systemMsg = msg(1, "SYSTEM", "安全规则：禁止越权");
        MessageEntity userMsg = msg(2, "USER", "请帮我查制度");
        List<MessageEntity> history = new ArrayList<>(List.of(
                systemMsg,
                userMsg,
                assistantWithToolCall(3, "call_1", "knowledge_search"),
                oldTool,
                msg(5, "USER", "继续"),
                assistantWithToolCall(6, "call_2", "read_file"),
                recentTool,
                msg(8, "USER", "最近一条"),
                protectedTool));

        ContextToolResultPreprocessor.Result result = ContextToolResultPreprocessor.preprocess(
                history, history, 2, config());

        assertThat(result.changed()).isTrue();
        assertThat(result.clearedCount()).isEqualTo(1);
        assertThat(result.foldedCount()).isEqualTo(1);
        assertThat(result.keptToolCount()).isEqualTo(0);
        assertThat(result.eligibleToolCount()).isEqualTo(2);
        assertThat(result.savedTokens()).isGreaterThan(0L);
        assertThat(result.beforeTokens()).isGreaterThan(result.afterTokens());

        // Raw entities are never mutated / deleted: all original rows still available.
        assertThat(oldTool.getContent()).isEqualTo(oldContent);
        assertThat(recentTool.getContent()).isEqualTo(recentLarge);
        assertThat(protectedTool.getContent()).isEqualTo(protectedContent);

        MessageEntity cleared = result.messages().get(3);
        assertThat(cleared.getId()).isEqualTo(4L);
        assertThat(cleared.getContent())
                .contains("[tool result cleared")
                .contains("tool=knowledge_search")
                .contains("tool_call_id=call_1")
                .contains("msg #4")
                .contains("pointer=harness_message #4")
                .contains("年假12.5天")
                .contains("审批权限仅限部门经理")
                .contains("2027年1月18号");
        assertThat(cleared.getContent().length()).isLessThanOrEqualTo(500);

        MessageEntity folded = result.messages().get(6);
        assertThat(folded.getId()).isEqualTo(7L);
        assertThat(folded.getContent())
                .contains("[tool result folded")
                .contains("tool=read_file")
                .contains("tool_call_id=call_2")
                .contains("msg #7")
                .contains("pointer=harness_message #7")
                .contains("head:")
                .contains("tail:")
                .contains("80元")
                .contains("2026年12月31日前执行")
                .contains("财务审批权限仅限财务经理");
        assertThat(folded.getContent().length()).isLessThanOrEqualTo(400);

        // Protected recent K rows and non-tool rows are byte-for-byte unchanged.
        assertThat(result.messages().get(8).getContent()).isEqualTo(protectedContent);
        assertThat(result.messages().get(0).getContent()).isEqualTo("安全规则：禁止越权");
        assertThat(result.messages().get(1).getContent()).isEqualTo("请帮我查制度");
        assertThat(result.messages().get(2).getContent()).isEqualTo("calling knowledge_search");

        // Same input -> identical result (deterministic / stable history prefix).
        ContextToolResultPreprocessor.Result again = ContextToolResultPreprocessor.preprocess(
                history, history, 2, config());
        assertThat(again.messages()).extracting(MessageEntity::getContent)
                .containsExactlyElementsOf(result.messages().stream().map(MessageEntity::getContent).toList());
        assertThat(again.clearedCount()).isEqualTo(result.clearedCount());
        assertThat(again.foldedCount()).isEqualTo(result.foldedCount());
        assertThat(again.savedTokens()).isEqualTo(result.savedTokens());
    }

    @Test
    void redactsPiiInDerivedPlaceholderAndFoldedContentWhileKeepingBusinessFacts() {
        HarnessProperties.ContextCompression cfg = config();
        cfg.setPreLayerClearWindowMessages(1);
        String content = "邮箱 alice@example.com，手机 13800138000。年假12.5天，部门经理审批。" + "x".repeat(400);
        MessageEntity oldTool = tool(3, content, "call_1");
        List<MessageEntity> history = List.of(
                assistantWithToolCall(1, "call_1", "crm_lookup"),
                oldTool,
                msg(4, "USER", "继续"),
                msg(5, "USER", "最近"),
                msg(6, "ASSISTANT", "好"));
        ContextToolResultPreprocessor.Result result = ContextToolResultPreprocessor.preprocess(
                history, history, 2, cfg);

        assertThat(result.clearedCount()).isEqualTo(1);
        String cleared = result.messages().get(1).getContent();
        assertThat(cleared)
                .doesNotContain("alice@example.com")
                .doesNotContain("13800138000")
                .contains("[EMAIL]")
                .contains("[PHONE]")
                .contains("12.5天");
        assertThat(oldTool.getContent()).contains("alice@example.com");
    }

    @Test
    void smallToolResultsAndRecentZoneSmallResultsAreKeptUnchanged() {
        HarnessProperties.ContextCompression cfg = config();
        cfg.setPreLayerFoldMaxChars(4000);
        cfg.setPreLayerClearWindowMessages(10);
        String small = "小结果 12.5天";
        MessageEntity smallTool = tool(3, small, "call_1");
        List<MessageEntity> history = List.of(
                msg(1, "USER", "问题"),
                assistantWithToolCall(2, "call_1", "lookup"),
                smallTool,
                msg(4, "USER", "继续"),
                msg(5, "USER", "最近"));

        ContextToolResultPreprocessor.Result result = ContextToolResultPreprocessor.preprocess(
                history, history, 2, cfg);

        assertThat(result.changed()).isFalse();
        assertThat(result.eligibleToolCount()).isEqualTo(0);
        assertThat(result.messages().get(2).getContent()).isEqualTo(small);
        assertThat(result.savedTokens()).isEqualTo(0L);
    }

    @Test
    void malformedOrMissingFieldsDegradeToUnknownToolNameWithoutThrowing() {
        HarnessProperties.ContextCompression cfg = config();
        cfg.setPreLayerClearWindowMessages(1);
        MessageEntity tool = tool(3, "长内容 12.5天".repeat(80), "call_x");
        tool.setToolCallsJson("{not-json");
        MessageEntity nullContent = tool(4, null, null);
        List<MessageEntity> history = List.of(
                msg(1, "USER", "问题"),
                tool,
                nullContent,
                msg(5, "USER", "继续"),
                msg(6, "USER", "最近"));

        ContextToolResultPreprocessor.Result result = ContextToolResultPreprocessor.preprocess(
                history, history, 2, cfg);

        assertThat(result.clearedCount()).isEqualTo(1);
        String cleared = result.messages().get(1).getContent();
        assertThat(cleared)
                .contains("tool=unknown")
                .contains("tool_call_id=call_x")
                .contains("msg #3");
        assertThat(result.messages().get(2).getContent()).isNull();
    }
}
