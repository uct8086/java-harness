package uct8086.ai.vector;

/**
 * Server-side filter pushed into the pgvector similarity query.
 *
 * <p>Knowledge filters enforce tenant visibility ({@code visibility='shared' OR
 * user_id=userId}), collection and document scope. Memory filters enforce per-user
 * isolation and the user scope; callers still hydrate/verify rows against MySQL.
 */
public record VectorQueryFilter(
        String sourceType,
        Long userId,
        String collection,
        String documentId,
        String status,
        String scopeType,
        String scopeId) {

    public static VectorQueryFilter knowledge(Long userId, String collection, String documentId) {
        return new VectorQueryFilter(VectorIndexSettings.SOURCE_TYPE_KNOWLEDGE, userId,
                blankToNull(collection), blankToNull(documentId), "active", null, null);
    }

    public static VectorQueryFilter knowledge(Long userId) {
        return knowledge(userId, null, null);
    }

    public static VectorQueryFilter memory(Long userId) {
        String scopeId = userId == null ? null : String.valueOf(userId);
        return new VectorQueryFilter(VectorIndexSettings.SOURCE_TYPE_MEMORY, userId,
                null, null, "active", "user", scopeId);
    }

    public static VectorQueryFilter sourceType(String sourceType) {
        return new VectorQueryFilter(sourceType, null, null, null, null, null, null);
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
