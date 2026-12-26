package uct8086.ai.core.context;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

/**
 * Structured summary schema produced by the context-compression LLM.
 *
 * <p>Fixed fields: {@code goal}, {@code confirmedFacts}, {@code constraints},
 * {@code permissions}, {@code entities}, {@code decisions}, {@code toolResults},
 * {@code openQuestions}, {@code pinnedFacts}. Lists are immutable and never null.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ContextSummary(
        String goal,
        List<String> confirmedFacts,
        List<String> constraints,
        List<String> permissions,
        List<String> entities,
        List<String> decisions,
        List<ToolResult> toolResults,
        List<String> openQuestions,
        List<String> pinnedFacts
) {

    public ContextSummary {
        goal = goal == null || goal.isBlank() ? null : goal.trim();
        confirmedFacts = immutable(confirmedFacts);
        constraints = immutable(constraints);
        permissions = immutable(permissions);
        entities = immutable(entities);
        decisions = immutable(decisions);
        toolResults = toolResults == null ? List.of() : List.copyOf(toolResults);
        openQuestions = immutable(openQuestions);
        pinnedFacts = immutable(pinnedFacts);
    }

    private static List<String> immutable(List<String> source) {
        return source == null ? List.of() : source.stream()
                .filter(s -> s != null)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    public static ContextSummary empty() {
        return new ContextSummary(null, List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of());
    }

    public boolean isEmpty() {
        return goal == null && confirmedFacts.isEmpty() && constraints.isEmpty()
                && permissions.isEmpty() && entities.isEmpty() && decisions.isEmpty()
                && toolResults.isEmpty() && openQuestions.isEmpty() && pinnedFacts.isEmpty();
    }

    /**
     * Tool result summary with an optional pointer back to the raw event/artifact.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ToolResult(String tool, String summary, String reference) {
        public ToolResult {
            tool = tool == null ? "" : tool.trim();
            summary = summary == null ? "" : summary.trim();
            reference = reference == null || reference.isBlank() ? null : reference.trim();
        }
    }
}
