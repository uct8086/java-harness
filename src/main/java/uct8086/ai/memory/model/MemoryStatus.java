package uct8086.ai.memory.model;

/**
 * Lifecycle status of a memory entry.
 */
public enum MemoryStatus {
    ACTIVE("active"),
    SUPERSEDED("superseded"),
    FORGOTTEN("forgotten");

    private final String value;

    MemoryStatus(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    public static MemoryStatus from(String raw) {
        if (raw == null || raw.isBlank()) {
            return ACTIVE;
        }
        String normalized = raw.trim().toLowerCase();
        for (MemoryStatus status : values()) {
            if (status.value.equals(normalized)) {
                return status;
            }
        }
        return ACTIVE;
    }

    public static String normalize(String raw) {
        return from(raw).value;
    }
}
