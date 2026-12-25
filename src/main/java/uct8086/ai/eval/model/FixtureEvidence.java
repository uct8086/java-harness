package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * Fixture seeding/cleanup audit recorded on {@link TrialEvidence#fixture()}.
 *
 * <p>Only IDs created by this trial are listed and cleaned up; pre-existing baseline
 * data of the eval user (identical memory/knowledge content) is never deleted.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record FixtureEvidence(
        String seedStatus,
        String cleanupStatus,
        List<String> memoryIds,
        List<String> knowledgeIds,
        List<String> mcpServerIds,
        List<String> workspaceFiles,
        List<String> errors
) {
    public static final String STATUS_OK = "OK";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_SKIPPED = "SKIPPED";

    public FixtureEvidence {
        memoryIds = memoryIds == null ? List.of() : List.copyOf(memoryIds);
        knowledgeIds = knowledgeIds == null ? List.of() : List.copyOf(knowledgeIds);
        mcpServerIds = mcpServerIds == null ? List.of() : List.copyOf(mcpServerIds);
        workspaceFiles = workspaceFiles == null ? List.of() : List.copyOf(workspaceFiles);
        errors = errors == null ? List.of() : List.copyOf(errors);
    }
}
