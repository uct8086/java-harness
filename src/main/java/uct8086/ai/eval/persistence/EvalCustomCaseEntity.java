package uct8086.ai.eval.persistence;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Persistent custom / production-backfill evaluation case ({@code eval_custom_case}).
 * Primary key is the composite {@code (suite_id, case_id)}; the case itself is stored
 * as a complete {@code EvalCase} JSON snapshot in {@code case_json}.
 */
@Data
@TableName("eval_custom_case")
public class EvalCustomCaseEntity {

    @TableField("suite_id")
    private String suiteId;

    @TableField("case_id")
    private String caseId;

    @TableField("version")
    private Integer version;

    @TableField("case_json")
    private String caseJson;

    @TableField("enabled")
    private Boolean enabled;

    @TableField("source_trace_id")
    private String sourceTraceId;

    @TableField("source_session_id")
    private String sourceSessionId;

    @TableField("source_trial_id")
    private String sourceTrialId;

    @TableField("created_by")
    private Long createdBy;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
