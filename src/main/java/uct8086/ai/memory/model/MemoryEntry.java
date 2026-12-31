package uct8086.ai.memory.model;

import java.time.Instant;
import java.util.UUID;
import uct8086.ai.memory.service.MemoryService;

/**
 * A long-term memory entry (persistent, cross-session facts / preferences / rules).
 *
 * <p>Backwards compatibility: the original five components ({@code id, category, content,
 * createdAt, updatedAt}) remain first and all new columns are nullable/defaulted, so existing
 * API JSON responses and callers using the legacy constructors keep working.
 *
 * <p>v1 is user-scoped: {@code scopeType = "user"} and {@code scopeId = String.valueOf(userId)}
 * are normalized by {@link MemoryService} on write.
 */
public record MemoryEntry(
        String id,
        String category,
        String content,
        Instant createdAt,
        Instant updatedAt,
        String scopeType,
        String scopeId,
        String kind,
        String status,
        String sourceType,
        String sourceRef,
        Integer importance,
        Boolean verified,
        Double confidence,
        String supersedesId,
        String contentHash,
        Integer accessCount,
        Instant lastAccessedAt,
        Instant validFrom,
        Instant validTo,
        Instant deletedAt
) {

    public static final int MIN_IMPORTANCE = 1;
    public static final int MAX_IMPORTANCE = 5;
    public static final int DEFAULT_IMPORTANCE = 3;

    public MemoryEntry {
        category = (category == null || category.isBlank()) ? "general" : category.trim();
        scopeType = (scopeType == null || scopeType.isBlank()) ? "user" : scopeType.trim();
        scopeId = scopeId == null ? "" : scopeId;
        kind = MemoryKind.normalize(kind, MemoryKind.FACT);
        status = MemoryStatus.normalize(status);
        sourceType = MemorySourceType.normalize(sourceType, MemorySourceType.USER_STATED);
        importance = importance == null ? DEFAULT_IMPORTANCE : clampImportance(importance);
        verified = verified != null && verified;
        accessCount = accessCount == null ? 0 : Math.max(0, accessCount);
    }

    /** Legacy constructor: creates a new user-stated fact with a generated id. */
    public MemoryEntry(String category, String content) {
        this(UUID.randomUUID().toString(), category, content, Instant.now(), Instant.now());
    }

    /** Legacy constructor used by older callers (Bean/API/vector fallback). */
    public MemoryEntry(String id, String category, String content, Instant createdAt, Instant updatedAt) {
        this(id, category, content, createdAt, updatedAt,
                "user", "", MemoryKind.FACT.value(), MemoryStatus.ACTIVE.value(),
                MemorySourceType.USER_STATED.value(), null, DEFAULT_IMPORTANCE, false,
                null, null, null, 0, null, null, null, null);
    }

    /**
     * Convenience constructor for services/tools/consolidator: creates a new entry with
     * generated id and timestamps, default user scope, and explicit kind/source metadata.
     */
    public MemoryEntry(String category, String content, String kind, String sourceType,
                       Integer importance, String sourceRef, Boolean verified) {
        this(UUID.randomUUID().toString(), category, content, Instant.now(), Instant.now(),
                "user", "", kind, MemoryStatus.ACTIVE.value(), sourceType, sourceRef,
                importance, verified, null, null, null, 0, null, null, null, null);
    }

    public MemoryEntry update(String newContent) {
        return withContent(category, newContent);
    }

    /** Return a copy with a new category/content, preserving all v1 metadata fields. */
    public MemoryEntry withContent(String newCategory, String newContent) {
        return new MemoryEntry(id, newCategory, newContent, createdAt, Instant.now(),
                scopeType, scopeId, kind, status, sourceType, sourceRef, importance, verified,
                confidence, supersedesId, contentHash, accessCount, lastAccessedAt,
                validFrom, validTo, deletedAt);
    }

    public boolean isActive() {
        return MemoryStatus.ACTIVE.value().equals(status);
    }

    public static int clampImportance(Integer value) {
        if (value == null) {
            return DEFAULT_IMPORTANCE;
        }
        return Math.max(MIN_IMPORTANCE, Math.min(MAX_IMPORTANCE, value));
    }
}
