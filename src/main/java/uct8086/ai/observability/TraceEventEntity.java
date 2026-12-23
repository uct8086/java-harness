package uct8086.ai.observability;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Persistent full-flow trace event ({@code harness_trace_event}, append-only).
 */
@Data
@TableName("harness_trace_event")
public class TraceEventEntity {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("trace_id")
    private String traceId;

    @TableField("span_id")
    private String spanId;

    @TableField("parent_span_id")
    private String parentSpanId;

    @TableField("user_id")
    private Long userId;

    @TableField("session_id")
    private String sessionId;

    @TableField("stage")
    private String stage;

    @TableField("name")
    private String name;

    @TableField("status")
    private String status;

    @TableField("duration_ms")
    private Long durationMs;

    @TableField("attributes_json")
    private String attributesJson;

    @TableField("created_at")
    private LocalDateTime createdAt;
}
