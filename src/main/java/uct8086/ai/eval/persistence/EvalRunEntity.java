package uct8086.ai.eval.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** Persistent evaluation run ({@code eval_run}). */
@Data
@TableName("eval_run")
public class EvalRunEntity {

    @TableId(value = "id", type = IdType.INPUT)
    private String id;

    @TableField("suite_id")
    private String suiteId;

    @TableField("suite_version")
    private Integer suiteVersion;

    @TableField("suite_hash")
    private String suiteHash;

    @TableField("name")
    private String name;

    @TableField("note")
    private String note;

    @TableField("status")
    private String status;

    @TableField("epochs")
    private Integer epochs;

    @TableField("planned_trials")
    private Integer plannedTrials;

    @TableField("pass_count")
    private Integer passCount;

    @TableField("fail_count")
    private Integer failCount;

    @TableField("error_count")
    private Integer errorCount;

    @TableField("limit_count")
    private Integer limitCount;

    @TableField("unscored_count")
    private Integer unscoredCount;

    @TableField("cancelled_count")
    private Integer cancelledCount;

    @TableField("excluded_count")
    private Integer excludedCount;

    @TableField("zeroed_count")
    private Integer zeroedCount;

    @TableField("metrics_json")
    private String metricsJson;

    @TableField("slices_json")
    private String slicesJson;

    @TableField("gate_json")
    private String gateJson;

    @TableField("manifest_json")
    private String manifestJson;

    @TableField("baseline_run_id")
    private String baselineRunId;

    @TableField("experiment_id")
    private String experimentId;

    @TableField("experiment_name")
    private String experimentName;

    @TableField("variant_name")
    private String variantName;

    @TableField("created_by")
    private Long createdBy;

    @TableField("error_message")
    private String errorMessage;

    @TableField("started_at")
    private LocalDateTime startedAt;

    @TableField("finished_at")
    private LocalDateTime finishedAt;

    @TableField("created_at")
    private LocalDateTime createdAt;
}
