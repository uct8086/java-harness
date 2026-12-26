package uct8086.ai.core.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;

/**
 * Strict parser/validator for the summary LLM JSON response.
 *
 * <p>Tolerates ```json fences and surrounding prose (same approach as the
 * conversation-understander), then validates root type, field types, per-item length
 * and per-list count limits. Unknown fields are ignored; missing list fields are
 * treated as empty; wrong types / over-limit values / empty summaries are rejected
 * with a short machine-readable reason so the caller can fall back without persisting.
 */
public final class ContextSummaryParser {

    private ContextSummaryParser() {
    }

    /** Extract the first JSON object from a model response (tolerates fences/prose). */
    public static String extractJsonObject(String response) {
        if (response == null) {
            return "";
        }
        String s = response.trim();
        if (s.startsWith("```")) {
            int firstNewline = s.indexOf('\n');
            if (firstNewline >= 0) {
                s = s.substring(firstNewline + 1);
            } else {
                s = s.substring(3);
            }
            s = s.trim();
            int fenceEnd = s.lastIndexOf("```");
            if (fenceEnd >= 0) {
                s = s.substring(0, fenceEnd);
            }
            s = s.trim();
        }
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start >= 0 && end > start) {
            s = s.substring(start, end + 1);
        }
        return s.trim();
    }

    /** Parse a model response into a validated {@link ContextSummary}. */
    public static ContextSummary parseResponse(String responseText, ObjectMapper mapper,
                                               int maxItems, int maxItemChars)
            throws ContextSummaryFormatException {
        if (responseText == null || responseText.isBlank()) {
            throw new ContextSummaryFormatException("empty_response", "empty summary response");
        }
        String json = extractJsonObject(responseText);
        if (json.isBlank() || !json.startsWith("{")) {
            throw new ContextSummaryFormatException("invalid_json", "no JSON object in response");
        }
        try {
            JsonNode root = mapper.readTree(json);
            return parseNode(root, maxItems, maxItemChars);
        } catch (ContextSummaryFormatException e) {
            throw e;
        } catch (Exception e) {
            throw new ContextSummaryFormatException("invalid_json", "invalid JSON: " + e.getMessage());
        }
    }

    /** Validate an already parsed JSON node against the summary schema/limits. */
    public static ContextSummary parseNode(JsonNode root, int maxItems, int maxItemChars)
            throws ContextSummaryFormatException {
        if (root == null || !root.isObject()) {
            throw new ContextSummaryFormatException("invalid_json", "root must be a JSON object");
        }
        int itemLimit = maxItems > 0 ? maxItems : 20;
        int charLimit = maxItemChars > 0 ? maxItemChars : 400;

        String goal = null;
        JsonNode goalNode = root.get("goal");
        if (goalNode != null && !goalNode.isNull()) {
            if (!goalNode.isTextual()) {
                throw new ContextSummaryFormatException("invalid_field_type", "goal must be a string");
            }
            goal = goalNode.asText().trim();
            if (goal.length() > charLimit) {
                throw new ContextSummaryFormatException("schema_limit_exceeded", "goal exceeds max chars");
            }
            if (goal.isEmpty()) {
                goal = null;
            }
        }
        List<String> confirmedFacts = stringList(root, "confirmedFacts", itemLimit, charLimit);
        List<String> constraints = stringList(root, "constraints", itemLimit, charLimit);
        List<String> permissions = stringList(root, "permissions", itemLimit, charLimit);
        List<String> entities = stringList(root, "entities", itemLimit, charLimit);
        List<String> decisions = stringList(root, "decisions", itemLimit, charLimit);
        List<ContextSummary.ToolResult> toolResults =
                toolResults(root, "toolResults", itemLimit, charLimit);
        List<String> openQuestions = stringList(root, "openQuestions", itemLimit, charLimit);
        List<String> pinnedFacts = stringList(root, "pinnedFacts", itemLimit, charLimit);

        ContextSummary summary = new ContextSummary(goal, confirmedFacts, constraints, permissions,
                entities, decisions, toolResults, openQuestions, pinnedFacts);
        if (summary.isEmpty()) {
            throw new ContextSummaryFormatException("empty_summary", "summary has no content");
        }
        return summary;
    }

    /** Lenient parse for stored JSON / previous summary extraction; returns null on failure. */
    public static ContextSummary parseLenient(ObjectMapper mapper, String json) {
        if (mapper == null || json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode root = mapper.readTree(json);
            if (root == null || !root.isObject()) {
                return null;
            }
            String goal = textOrNull(root.get("goal"));
            return new ContextSummary(
                    goal,
                    lenientList(root, "confirmedFacts"),
                    lenientList(root, "constraints"),
                    lenientList(root, "permissions"),
                    lenientList(root, "entities"),
                    lenientList(root, "decisions"),
                    lenientToolResults(root, "toolResults"),
                    lenientList(root, "openQuestions"),
                    lenientList(root, "pinnedFacts"));
        } catch (Exception e) {
            return null;
        }
    }

    private static List<String> stringList(JsonNode root, String field, int maxItems, int maxChars)
            throws ContextSummaryFormatException {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new ContextSummaryFormatException("invalid_field_type", field + " must be an array");
        }
        if (node.size() > maxItems) {
            throw new ContextSummaryFormatException("schema_limit_exceeded",
                    field + " exceeds max items (" + maxItems + ")");
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : node) {
            if (item == null || !item.isTextual()) {
                throw new ContextSummaryFormatException("invalid_field_type",
                        field + " items must be strings");
            }
            String value = item.asText().trim();
            if (value.length() > maxChars) {
                throw new ContextSummaryFormatException("schema_limit_exceeded",
                        field + " item exceeds max chars");
            }
            if (!value.isEmpty()) {
                out.add(value);
            }
        }
        return List.copyOf(out);
    }

    private static List<ContextSummary.ToolResult> toolResults(JsonNode root, String field,
                                                               int maxItems, int maxChars)
            throws ContextSummaryFormatException {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new ContextSummaryFormatException("invalid_field_type", field + " must be an array");
        }
        if (node.size() > maxItems) {
            throw new ContextSummaryFormatException("schema_limit_exceeded",
                    field + " exceeds max items");
        }
        List<ContextSummary.ToolResult> out = new ArrayList<>();
        for (JsonNode item : node) {
            if (item == null || !item.isObject()) {
                throw new ContextSummaryFormatException("invalid_field_type",
                        field + " items must be objects");
            }
            String tool = requiredText(item.get("tool"), field + ".tool", maxChars);
            String summary = requiredText(item.get("summary"), field + ".summary", maxChars);
            String reference = optionalText(item.get("reference"), field + ".reference", maxChars);
            out.add(new ContextSummary.ToolResult(tool, summary, reference));
        }
        return List.copyOf(out);
    }

    private static String requiredText(JsonNode node, String label, int maxChars)
            throws ContextSummaryFormatException {
        if (node == null || node.isNull() || !node.isTextual()) {
            throw new ContextSummaryFormatException("invalid_field_type", label + " must be a string");
        }
        String value = node.asText().trim();
        if (value.length() > maxChars) {
            throw new ContextSummaryFormatException("schema_limit_exceeded",
                    label + " exceeds max chars");
        }
        if (value.isEmpty()) {
            throw new ContextSummaryFormatException("invalid_field_type", label + " must not be blank");
        }
        return value;
    }

    private static String optionalText(JsonNode node, String label, int maxChars)
            throws ContextSummaryFormatException {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new ContextSummaryFormatException("invalid_field_type", label + " must be a string");
        }
        String value = node.asText().trim();
        if (value.length() > maxChars) {
            throw new ContextSummaryFormatException("schema_limit_exceeded",
                    label + " exceeds max chars");
        }
        return value.isEmpty() ? null : value;
    }

    private static List<String> lenientList(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : node) {
            if (item != null && item.isTextual() && !item.asText().isBlank()) {
                out.add(item.asText().trim());
            }
        }
        return out;
    }

    private static List<ContextSummary.ToolResult> lenientToolResults(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<ContextSummary.ToolResult> out = new ArrayList<>();
        for (JsonNode item : node) {
            if (item != null && item.isObject()) {
                out.add(new ContextSummary.ToolResult(
                        textOrNull(item.get("tool")),
                        textOrNull(item.get("summary")),
                        textOrNull(item.get("reference"))));
            }
        }
        return out;
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isNull() || !node.isTextual()) {
            return null;
        }
        String value = node.asText().trim();
        return value.isEmpty() ? null : value;
    }
}
