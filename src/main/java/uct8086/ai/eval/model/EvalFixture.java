package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Evaluation fixture declared at suite or case level (snake_case YAML keys are normalized
 * to camelCase by {@code SuiteYamlLoader}).
 *
 * <p>Merge rule (documented in docs/evaluation.md): suite fixture is the default and the
 * case fixture overrides/appends — {@code memories}/{@code knowledge}/{@code mcpServers}
 * lists are concatenated (suite entries first, case entries after) and
 * {@code workspaceFiles} maps are merged with the case overriding the same relative path.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record EvalFixture(
        List<MemoryFixture> memories,
        List<KnowledgeFixture> knowledge,
        List<McpServerFixture> mcpServers,
        Map<String, String> workspaceFiles
) {
    public EvalFixture {
        memories = memories == null ? List.of() : List.copyOf(memories);
        knowledge = knowledge == null ? List.of() : List.copyOf(knowledge);
        mcpServers = mcpServers == null ? List.of() : List.copyOf(mcpServers);
        workspaceFiles = workspaceFiles == null
                ? Map.of()
                : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(workspaceFiles));
    }

    public static EvalFixture empty() {
        return new EvalFixture(List.of(), List.of(), List.of(), Map.of());
    }

    public boolean isEmpty() {
        return memories.isEmpty() && knowledge.isEmpty() && mcpServers.isEmpty()
                && workspaceFiles.isEmpty();
    }

    /** Merge this (base/default, typically suite) fixture with a case override. */
    public EvalFixture mergeWith(EvalFixture override) {
        if (override == null || override.isEmpty()) {
            return this;
        }
        if (this.isEmpty()) {
            return override;
        }
        List<MemoryFixture> mergedMemories = new ArrayList<>(memories);
        mergedMemories.addAll(override.memories());
        List<KnowledgeFixture> mergedKnowledge = new ArrayList<>(knowledge);
        mergedKnowledge.addAll(override.knowledge());
        List<McpServerFixture> mergedMcp = new ArrayList<>(mcpServers);
        mergedMcp.addAll(override.mcpServers());
        Map<String, String> mergedFiles = new LinkedHashMap<>(workspaceFiles);
        mergedFiles.putAll(override.workspaceFiles());
        return new EvalFixture(mergedMemories, mergedKnowledge, mergedMcp, mergedFiles);
    }

    /** Null-safe merge helper: suite fixture as default, case fixture overrides/appends. */
    public static EvalFixture merge(EvalFixture suite, EvalFixture caseFixture) {
        EvalFixture base = suite == null ? empty() : suite;
        return base.mergeWith(caseFixture);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MemoryFixture(
            String category,
            String content,
            String kind,
            Integer importance
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record KnowledgeFixture(
            String title,
            String content,
            String collection,
            String visibility
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record McpServerFixture(
            String name,
            String type,
            String url,
            String command,
            List<String> args,
            Boolean enabled
    ) {
        public McpServerFixture {
            args = args == null ? List.of() : List.copyOf(args);
        }
    }
}
