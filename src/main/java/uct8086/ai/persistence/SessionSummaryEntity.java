package uct8086.ai.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Persistent, versioned session context-compression summary row
 * ({@code harness_session_summary}). Raw messages in {@code harness_message} remain the
 * source of truth; summaries are rebuildable views and old versions are kept for replay.
 */
@Data
@TableName("harness_session_summary")
public class SessionSummaryEntity {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("session_id")
    private String sessionId;

    @TableField("user_id")
    private Long userId;

    @TableField("version")
    private Integer version;

    @TableField("up_to_message_id")
    private Long upToMessageId;

    @TableField("summary_text")
    private String summaryText;

    @TableField("summary_json")
    private String summaryJson;

    @TableField("pinned_facts_json")
    private String pinnedFactsJson;

    @TableField("token_count")
    private Integer tokenCount;

    @TableField("source_message_count")
    private Integer sourceMessageCount;

    @TableField("model")
    private String model;

    @TableField("prompt_version")
    private String promptVersion;

    @TableField("duration_ms")
    private Long durationMs;

    @TableField("created_at")
    private LocalDateTime createdAt;
}
