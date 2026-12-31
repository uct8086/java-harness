package uct8086.ai.memory.model;

import java.time.Instant;

/**
 * Append-only memory change history entry (one row per add/update/supersede/forget/restore/merge).
 *
 * @param id        auto-increment row id
 * @param memoryId  affected memory id (may reference a forgotten/superseded row)
 * @param userId    owning user
 * @param action    add / update / supersede / forget / restore / merge / promote / demote
 * @param beforeJson snapshot before the change (JSON, null for add)
 * @param afterJson  snapshot after the change (JSON)
 * @param actor     user / agent / consolidator / maintenance / admin
 * @param sessionId originating session id when available
 * @param reason    human-readable reason
 * @param undoable  whether the change is conceptually reversible
 * @param createdAt when the change happened
 */
public record MemoryHistoryEntry(
        Long id,
        String memoryId,
        Long userId,
        String action,
        String beforeJson,
        String afterJson,
        String actor,
        String sessionId,
        String reason,
        Boolean undoable,
        Instant createdAt
) {
    public static final String ACTION_ADD = "add";
    public static final String ACTION_UPDATE = "update";
    public static final String ACTION_SUPERSEDE = "supersede";
    public static final String ACTION_FORGET = "forget";
    public static final String ACTION_RESTORE = "restore";
    public static final String ACTION_MERGE = "merge";
}
