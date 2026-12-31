package uct8086.ai.rag.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import uct8086.ai.rag.knowledge.LegacyKnowledgeMigrator;

/**
 * Result of {@code POST /api/knowledge/migrate-legacy}: counts of legacy
 * {@code public.vector_store} rows scanned/migrated and up to
 * {@link LegacyKnowledgeMigrator#MAX_ERRORS} per-row errors.
 */
public record LegacyMigrationResult(
        boolean ok,
        boolean dryRun,
        int scanned,
        int migrated,
        int duplicate,
        int skippedEmpty,
        int failed,
        int deletedLegacy,
        List<LegacyMigrationError> errors,
        String error) {

    public LegacyMigrationResult {
        errors = errors == null ? List.of() : List.copyOf(errors);
    }

    /** One failed legacy row. */
    public record LegacyMigrationError(String legacyId, String error) {
    }

    public static LegacyMigrationResult failure(String error) {
        return new LegacyMigrationResult(false, false, 0, 0, 0, 0, 0, 0,
                List.of(), error);
    }

    public static LegacyMigrationResult success(boolean dryRun, int scanned, int migrated,
                                                int duplicate, int skippedEmpty, int failed,
                                                int deletedLegacy,
                                                List<LegacyMigrationError> errors) {
        return new LegacyMigrationResult(true, dryRun, scanned, migrated, duplicate,
                skippedEmpty, failed, deletedLegacy, errors, null);
    }

    /**
     * Response body matching the HTTP contract: failure responses carry only
     * {@code ok}/{@code error}; success responses carry the full statistics.
     */
    public Map<String, Object> toResponseMap() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", ok);
        if (!ok) {
            body.put("error", error != null ? error : "legacy migration failed");
            return body;
        }
        body.put("dryRun", dryRun);
        body.put("scanned", scanned);
        body.put("migrated", migrated);
        body.put("duplicate", duplicate);
        body.put("skippedEmpty", skippedEmpty);
        body.put("failed", failed);
        body.put("deletedLegacy", deletedLegacy);
        body.put("errors", new ArrayList<>(errors));
        return body;
    }
}
