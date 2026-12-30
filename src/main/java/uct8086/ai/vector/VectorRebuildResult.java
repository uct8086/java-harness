package uct8086.ai.vector;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Result of a knowledge or memory vector backfill/rebuild run.
 *
 * <p>{@code scanned} is the number of candidate rows inspected; {@code indexed},
 * {@code skipped} and {@code failed} are store-level counts. In {@code dryRun} mode no
 * writes happen and {@code indexed}/{@code skipped}/{@code failed} are all 0.
 */
public record VectorRebuildResult(
        boolean success,
        String sourceType,
        Long userId,
        String collection,
        boolean dryRun,
        boolean force,
        int scanned,
        int indexed,
        int skipped,
        int failed,
        long durationMs,
        List<String> errors) {

    public VectorRebuildResult {
        errors = errors == null ? List.of() : List.copyOf(errors);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", success);
        body.put("sourceType", sourceType);
        body.put("dryRun", dryRun);
        body.put("force", force);
        body.put("scanned", scanned);
        body.put("indexed", indexed);
        body.put("skipped", skipped);
        body.put("failed", failed);
        body.put("durationMs", durationMs);
        if (collection != null) {
            body.put("collection", collection);
        }
        if (!errors.isEmpty()) {
            body.put("errors", errors);
        }
        return body;
    }

    /** Standard failure response used by HTTP endpoints when the rebuild service is unavailable. */
    public static Map<String, Object> failureMap(String error) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("error", error == null || error.isBlank() ? "vector rebuild failed" : error);
        return body;
    }
}
