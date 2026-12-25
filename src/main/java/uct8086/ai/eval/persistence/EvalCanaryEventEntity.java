package uct8086.ai.eval.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** Persistent canary event / alert audit row ({@code eval_canary_event}, B2). */
@Data
@TableName("eval_canary_event")
public class EvalCanaryEventEntity {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("run_id")
    private String runId;

    @TableField("suite_id")
    private String suiteId;

    @TableField("triggered_by")
    private String triggeredBy;

    @TableField("alert_triggered")
    private Boolean alertTriggered;

    @TableField("alert_reasons_json")
    private String alertReasonsJson;

    @TableField("webhook_status")
    private String webhookStatus;

    @TableField("webhook_error")
    private String webhookError;

    @TableField("pass_at1")
    private Double passAt1;

    @TableField("gate_passed")
    private Boolean gatePassed;

    @TableField("created_at")
    private LocalDateTime createdAt;
}
