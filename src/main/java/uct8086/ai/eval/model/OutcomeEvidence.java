package uct8086.ai.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * P1 Outcome evidence snapshot collected after a trial and before sandbox cleanup.
 * Contains the workspace file inventory (relative path, size, sha256 and bounded content)
 * plus read-only DB query results for the case's {@code assertions.outcome.db_queries}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OutcomeEvidence(
        WorkspaceEvidence workspace,
        List<DbCheckEvidence> dbChecks
) {
    public OutcomeEvidence {
        dbChecks = dbChecks == null ? List.of() : List.copyOf(dbChecks);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WorkspaceEvidence(
            String rootName,
            List<FileEvidence> files
    ) {
        public WorkspaceEvidence {
            files = files == null ? List.of() : List.copyOf(files);
        }

        public FileEvidence find(String relativePath) {
            if (relativePath == null || files.isEmpty()) {
                return null;
            }
            for (FileEvidence file : files) {
                if (relativePath.equals(file.path())) {
                    return file;
                }
            }
            return null;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FileEvidence(
            String path,
            long size,
            String sha256,
            String content,
            boolean truncated
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DbCheckEvidence(
            String name,
            String sql,
            String mode,
            String expected,
            String scalar,
            Long rowCount,
            String error
    ) {
    }
}
