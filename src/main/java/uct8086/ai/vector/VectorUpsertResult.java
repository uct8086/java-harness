package uct8086.ai.vector;

import java.util.List;

/** Result of one vector upsert batch: indexed / skipped-unchanged / failed counts. */
public record VectorUpsertResult(int indexed, int skipped, int failed, List<String> errors) {

    public VectorUpsertResult {
        errors = errors == null ? List.of() : List.copyOf(errors);
    }

    public boolean success() {
        return failed == 0;
    }

    public int total() {
        return indexed + skipped + failed;
    }

    public static VectorUpsertResult ok(int indexed, int skipped) {
        return new VectorUpsertResult(indexed, skipped, 0, List.of());
    }

    public static VectorUpsertResult failure(int failed, String error) {
        return new VectorUpsertResult(0, 0, failed,
                error == null || error.isBlank() ? List.of() : List.of(error));
    }
}
