package uct8086.ai.memory.merge;

/**
 * LLM (or deterministic) semantic-merge decision for an incoming memory relative to
 * existing similar candidates.
 *
 * @param action       {@code SKIP | UPDATE | MERGE | ADD}
 * @param targetId     existing candidate id (must be one of the supplied candidates)
 * @param mergedContent resulting content for UPDATE/MERGE (nullable → caller uses incoming)
 * @param category     optional resulting category
 * @param kind         optional normalized kind
 * @param importance   optional clamped importance (1-5)
 * @param reason       short human-readable reason (bounded)
 */
public record MergeDecision(
        String action,
        String targetId,
        String mergedContent,
        String category,
        String kind,
        Integer importance,
        String reason
) {
    public static final String ACTION_SKIP = "SKIP";
    public static final String ACTION_UPDATE = "UPDATE";
    public static final String ACTION_MERGE = "MERGE";
    public static final String ACTION_ADD = "ADD";

    public static MergeDecision add(String reason) {
        return new MergeDecision(ACTION_ADD, null, null, null, null, null, reason);
    }
}
