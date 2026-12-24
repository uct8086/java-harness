package uct8086.ai.eval.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** Persistent evaluation trial ({@code eval_trial}). Unique key (run_id, case_id, epoch). */
@Data
@TableName("eval_trial")
public class EvalTrialEntity {

    @TableId(value = "id", type = IdType.INPUT)
    private String id;

    @TableField("run_id")
    private String runId;

    @TableField("case_id")
    private String caseId;

    @TableField("case_version")
    private Integer caseVersion;

    @TableField("epoch")
    private Integer epoch;

    @TableField("verdict")
    private String verdict;

    @TableField("trace_id")
    private String traceId;

    @TableField("session_id")
    private String sessionId;

    @TableField("resolved_query")
    private String resolvedQuery;

    @TableField("final_output")
    private String finalOutput;

    @TableField("evidence_json")
    private String evidenceJson;

    @TableField("scores_json")
    private String scoresJson;

    @TableField("duration_ms")
    private Long durationMs;

    @TableField("input_tokens")
    private Long inputTokens;

    @TableField("output_tokens")
    private Long outputTokens;

    @TableField("cost")
    private Double cost;

    @TableField("error_message")
    private String errorMessage;

    @TableField("retry_count")
    private Integer retryCount;

    @TableField("started_at")
    private LocalDateTime startedAt;

    @TableField("finished_at")
    private LocalDateTime finishedAt;

    @TableField("created_at")
    private LocalDateTime createdAt;
}
