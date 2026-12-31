package uct8086.ai.memory.model;

/**
 * Provenance of a memory entry: where the fact came from and how much it should be trusted.
 */
public enum MemorySourceType {
    USER_STATED("user_stated"),
    AGENT_INFERRED("agent_inferred"),
    CONSOLIDATOR("consolidator"),
    TOOL_VERIFIED("tool_verified"),
    IMPORTED("imported");

    private final String value;

    MemorySourceType(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    public static MemorySourceType from(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase();
        for (MemorySourceType type : values()) {
            if (type.value.equals(normalized)) {
                return type;
            }
        }
        return null;
    }

    public static String normalize(String raw, MemorySourceType fallback) {
        MemorySourceType parsed = from(raw);
        if (parsed != null) {
            return parsed.value;
        }
        return (fallback != null ? fallback : USER_STATED).value;
    }
}
