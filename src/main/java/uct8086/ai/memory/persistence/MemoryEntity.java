package uct8086.ai.memory.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import uct8086.ai.memory.model.MemoryEntry;
import uct8086.ai.memory.model.MemoryKind;
import uct8086.ai.memory.model.MemorySourceType;
import uct8086.ai.memory.model.MemoryStatus;

/**
 * Persistent representation of a memory entry ({@code harness_memory}).
 */
@Data
@TableName("harness_memory")
public class MemoryEntity {

    @TableId(value = "id", type = IdType.INPUT)
    private String id;

    @TableField("user_id")
    private Long userId;

    @TableField("category")
    private String category;

    @TableField("content")
    private String content;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;

    @TableField("scope_type")
    private String scopeType;

    @TableField("scope_id")
    private String scopeId;

    @TableField("kind")
    private String kind;

    @TableField("status")
    private String status;

    @TableField("source_type")
    private String sourceType;

    @TableField("source_ref")
    private String sourceRef;

    @TableField("importance")
    private Integer importance;

    @TableField("verified")
    private Boolean verified;

    @TableField("confidence")
    private Double confidence;

    @TableField("supersedes_id")
    private String supersedesId;

    @TableField("content_hash")
    private String contentHash;

    @TableField("access_count")
    private Integer accessCount;

    @TableField("last_accessed_at")
    private LocalDateTime lastAccessedAt;

    @TableField("valid_from")
    private LocalDateTime validFrom;

    @TableField("valid_to")
    private LocalDateTime validTo;

    @TableField("deleted_at")
    private LocalDateTime deletedAt;

    /**
     * Convert to the domain {@link MemoryEntry} record, filling v1 defaults for legacy rows.
     */
    public MemoryEntry toEntry() {
        return new MemoryEntry(
                id,
                category,
                content,
                toInstant(createdAt),
                toInstant(updatedAt),
                scopeType == null || scopeType.isBlank() ? "user" : scopeType,
                scopeId == null ? "" : scopeId,
                MemoryKind.normalize(kind, MemoryKind.FACT),
                MemoryStatus.normalize(status),
                MemorySourceType.normalize(sourceType, MemorySourceType.USER_STATED),
                sourceRef,
                importance,
                verified,
                confidence,
                supersedesId,
                contentHash,
                accessCount,
                toInstant(lastAccessedAt),
                toInstant(validFrom),
                toInstant(validTo),
                toInstant(deletedAt)
        );
    }

    /**
     * Build an entity from a domain {@link MemoryEntry} for the given user.
     */
    public static MemoryEntity from(Long userId, MemoryEntry entry) {
        MemoryEntity e = new MemoryEntity();
        e.setId(entry.id());
        e.setUserId(userId);
        e.setCategory(entry.category());
        e.setContent(entry.content());
        e.setCreatedAt(fromInstant(entry.createdAt()));
        e.setUpdatedAt(fromInstant(entry.updatedAt()));
        e.setScopeType(entry.scopeType());
        e.setScopeId(entry.scopeId() == null || entry.scopeId().isBlank()
                ? String.valueOf(userId) : entry.scopeId());
        e.setKind(entry.kind());
        e.setStatus(entry.status());
        e.setSourceType(entry.sourceType());
        e.setSourceRef(entry.sourceRef());
        e.setImportance(entry.importance());
        e.setVerified(entry.verified());
        e.setConfidence(entry.confidence());
        e.setSupersedesId(entry.supersedesId());
        e.setContentHash(entry.contentHash());
        e.setAccessCount(entry.accessCount());
        e.setLastAccessedAt(fromInstant(entry.lastAccessedAt()));
        e.setValidFrom(fromInstant(entry.validFrom()));
        e.setValidTo(fromInstant(entry.validTo()));
        e.setDeletedAt(fromInstant(entry.deletedAt()));
        return e;
    }

    private static Instant toInstant(LocalDateTime dt) {
        return dt == null ? null : dt.atZone(ZoneId.systemDefault()).toInstant();
    }

    private static LocalDateTime fromInstant(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
    }
}
