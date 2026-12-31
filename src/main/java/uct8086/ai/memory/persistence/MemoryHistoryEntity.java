package uct8086.ai.memory.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import uct8086.ai.memory.model.MemoryHistoryEntry;

/**
 * Persistent representation of a memory change history row ({@code harness_memory_history}).
 */
@Data
@TableName("harness_memory_history")
public class MemoryHistoryEntity {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("memory_id")
    private String memoryId;

    @TableField("user_id")
    private Long userId;

    @TableField("action")
    private String action;

    @TableField("before_json")
    private String beforeJson;

    @TableField("after_json")
    private String afterJson;

    @TableField("actor")
    private String actor;

    @TableField("session_id")
    private String sessionId;

    @TableField("reason")
    private String reason;

    @TableField("undoable")
    private Boolean undoable;

    @TableField("created_at")
    private LocalDateTime createdAt;

    public MemoryHistoryEntry toEntry() {
        return new MemoryHistoryEntry(
                id,
                memoryId,
                userId,
                action,
                beforeJson,
                afterJson,
                actor,
                sessionId,
                reason,
                undoable == null || undoable,
                createdAt == null ? null : createdAt.atZone(ZoneId.systemDefault()).toInstant()
        );
    }

    public static MemoryHistoryEntity from(Long userId, String memoryId, String action,
                                           String beforeJson, String afterJson, String actor,
                                           String sessionId, String reason, boolean undoable) {
        MemoryHistoryEntity e = new MemoryHistoryEntity();
        e.setMemoryId(memoryId);
        e.setUserId(userId);
        e.setAction(action);
        e.setBeforeJson(beforeJson);
        e.setAfterJson(afterJson);
        e.setActor(actor);
        e.setSessionId(sessionId);
        e.setReason(reason);
        e.setUndoable(undoable);
        e.setCreatedAt(LocalDateTime.ofInstant(Instant.now(), ZoneId.systemDefault()));
        return e;
    }
}
