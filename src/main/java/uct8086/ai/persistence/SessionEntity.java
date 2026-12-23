package uct8086.ai.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Persistent representation of a conversation session.
 */
@Data
@TableName("harness_session")
public class SessionEntity {

    @TableId(value = "id", type = IdType.INPUT)
    private String id;

    @TableField("user_id")
    private Long userId;

    @TableField("name")
    private String name;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;

    @TableField("message_count")
    private int messageCount;

    /** Internal sessions (sub-agent sessions spawned by orchestration tools) are hidden from the session list. */
    @TableField("internal")
    private Boolean internal;

    /** Structured conversation state (JSON). Null or blank for legacy sessions means "no state". */
    @TableField("state_json")
    private String stateJson;
}
