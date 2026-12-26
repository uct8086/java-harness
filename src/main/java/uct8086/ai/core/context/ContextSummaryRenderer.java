package uct8086.ai.core.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.util.List;

/**
 * Deterministic renderer for structured {@link ContextSummary} content and the
 * PromptAssembler "Conversation Summary" section.
 */
public final class ContextSummaryRenderer {

    public static final int DEFAULT_MAX_CHARS = 3000;
    private static final ObjectMapper LENIENT_MAPPER = JsonMapper.builder()
            .findAndAddModules()
            .build();

    private ContextSummaryRenderer() {
    }

    /** Render structured fields to plain text (pinned critical facts first). */
    public static String render(ContextSummary summary, int maxChars) {
        if (summary == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        if (summary.goal() != null && !summary.goal().isBlank()) {
            sb.append("Goal: ").append(summary.goal()).append('\n');
        }
        appendList(sb, "Pinned critical facts", summary.pinnedFacts());
        appendList(sb, "Confirmed facts", summary.confirmedFacts());
        appendList(sb, "Constraints", summary.constraints());
        appendList(sb, "Permissions", summary.permissions());
        appendList(sb, "Entities", summary.entities());
        appendList(sb, "Decisions", summary.decisions());
        if (!summary.toolResults().isEmpty()) {
            sb.append("Tool results:\n");
            for (ContextSummary.ToolResult tr : summary.toolResults()) {
                sb.append("- ").append(tr.tool()).append(": ").append(tr.summary());
                if (tr.reference() != null && !tr.reference().isBlank()) {
                    sb.append(" [ref: ").append(tr.reference()).append(']');
                }
                sb.append('\n');
            }
        }
        appendList(sb, "Open questions", summary.openQuestions());
        return truncate(sb.toString().trim(), maxChars);
    }

    /** Render stored summary text, parsing {@code summaryJson} when text is missing. */
    public static String renderFromStorage(String summaryJson, String summaryText, int maxChars) {
        if (summaryText != null && !summaryText.isBlank()) {
            return truncate(summaryText.trim(), maxChars);
        }
        if (summaryJson != null && !summaryJson.isBlank()) {
            ContextSummary parsed = ContextSummaryParser.parseLenient(LENIENT_MAPPER, summaryJson);
            if (parsed != null) {
                return render(parsed, maxChars);
            }
        }
        return "";
    }

    /**
     * Build the full prompt section:
     * {@code --- Conversation Summary (compressed; covers up to message #id; version vN) ---}
     * plus body (fields + pinned facts) and the anti-hallucination/back-reference note.
     * Total length is bounded by {@code maxChars} when possible.
     */
    public static String buildConversationSummarySection(SessionSummary summary, int maxChars) {
        if (summary == null) {
            return "";
        }
        int limit = maxChars > 0 ? maxChars : DEFAULT_MAX_CHARS;
        String header = "--- Conversation Summary (compressed; covers up to message #"
                + summary.upToMessageId() + "; version v" + summary.version() + ") ---\n";
        String footer = "\nNote: 以上摘要仅覆盖已归档的较早消息（至 message #" + summary.upToMessageId()
                + "）；最近保留的原始消息仍完整在对话历史中。摘要外的精确细节请回查原始会话/事件，"
                + "不要编造摘要中未出现的事实。\n--- End Conversation Summary ---";
        int bodyBudget = Math.max(10, limit - header.length() - footer.length() - 1);
        String body = renderFromStorage(summary.summaryJson(), summary.summaryText(), bodyBudget);
        String block = header + body + footer;
        if (block.length() > limit) {
            block = block.substring(0, limit);
        }
        return block;
    }

    /** All textual values of a structured summary (used for key-fact validation blobs). */
    public static String collectStrings(ContextSummary summary) {
        if (summary == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        appendRaw(sb, summary.goal());
        appendAll(sb, summary.confirmedFacts());
        appendAll(sb, summary.constraints());
        appendAll(sb, summary.permissions());
        appendAll(sb, summary.entities());
        appendAll(sb, summary.decisions());
        for (ContextSummary.ToolResult tr : summary.toolResults()) {
            appendRaw(sb, tr.tool());
            appendRaw(sb, tr.summary());
            appendRaw(sb, tr.reference());
        }
        appendAll(sb, summary.openQuestions());
        appendAll(sb, summary.pinnedFacts());
        return sb.toString();
    }

    private static void appendList(StringBuilder sb, String title, List<String> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        sb.append(title).append(":\n");
        for (String item : items) {
            sb.append("- ").append(item).append('\n');
        }
    }

    private static void appendAll(StringBuilder sb, List<String> items) {
        if (items != null) {
            items.forEach(item -> appendRaw(sb, item));
        }
    }

    private static void appendRaw(StringBuilder sb, String value) {
        if (value != null && !value.isBlank()) {
            sb.append(value).append('\n');
        }
    }

    /** Truncate to maxChars (0/negative = no cap), appending an ellipsis when cut. */
    public static String truncate(String value, int maxChars) {
        if (value == null) {
            return "";
        }
        if (maxChars <= 0 || value.length() <= maxChars) {
            return value;
        }
        if (maxChars == 1) {
            return "…";
        }
        return value.substring(0, maxChars - 1) + "…";
    }
}
