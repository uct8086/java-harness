package uct8086.ai.memory.model;

/**
 * Kinds of long-term memory entries.
 *
 * <p>v1 keeps the set small and stable; the persisted column is {@code harness_memory.kind}
 * (VARCHAR). Unknown values fall back to {@link #FACT} when normalized.
 */
public enum MemoryKind {
    FACT("fact"),
    PREFERENCE("preference"),
    RULE("rule"),
    SUMMARY("summary");

    private final String value;

    MemoryKind(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    /**
     * Parse a persisted/LLM-provided kind (case-insensitive), returning {@code null} when unknown.
     */
    public static MemoryKind from(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase();
        for (MemoryKind kind : values()) {
            if (kind.value.equals(normalized)) {
                return kind;
            }
        }
        return null;
    }

    /**
     * Normalize a raw value to a valid kind, falling back to {@code fallback} (or FACT) when
     * the input is null/blank/unknown.
     */
    public static String normalize(String raw, MemoryKind fallback) {
        MemoryKind parsed = from(raw);
        if (parsed != null) {
            return parsed.value;
        }
        return (fallback != null ? fallback : FACT).value;
    }
}
