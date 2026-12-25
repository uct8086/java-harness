package uct8086.ai.core.tool;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * Persistent tool invocation journal row ({@code harness_tool_invocation}).
 *
 * <p>Serves as both audit log and side-effect idempotency journal. Sensitive arguments
 * and result text are redacted/truncated before persistence.
 */
@Data
@TableName("harness_tool_invocation")
public class ToolInvocationEntity {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("request_id")
    private String requestId;

    @TableField("run_id")
    private String runId;

    @TableField("session_id")
    private String sessionId;

    @TableField("user_id")
    private Long userId;

    @TableField("tool_call_id")
    private String toolCallId;

    @TableField("tool_name")
    private String toolName;

    @TableField("category")
    private String category;

    @TableField("status")
    private String status;

    @TableField("error_type")
    private String errorType;

    @TableField("idempotency_key")
    private String idempotencyKey;

    @TableField("arguments_hash")
    private String argumentsHash;

    @TableField("arguments_json")
    private String argumentsJson;

    @TableField("result_text")
    private String resultText;

    @TableField("attempts")
    private Integer attempts;

    @TableField("started_at")
    private LocalDateTime startedAt;

    @TableField("finished_at")
    private LocalDateTime finishedAt;

    @TableField("duration_ms")
    private Long durationMs;
}
