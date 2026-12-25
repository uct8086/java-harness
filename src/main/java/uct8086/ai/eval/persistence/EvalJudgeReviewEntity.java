package uct8086.ai.eval.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Persistent human judge review for one evaluation trial ({@code eval_judge_review},
 * P2 phase B). Single-reviewer design: one row per {@code trial_id}; a later review
 * overwrites the row and its reviewer snapshot (see docs/evaluation.md).
 */
@Data
@TableName("eval_judge_review")
public class EvalJudgeReviewEntity {

    @TableId(value = "id", type = IdType.INPUT)
    private String id;

    @TableField("trial_id")
    private String trialId;

    @TableField("run_id")
    private String runId;

    @TableField("suite_id")
    private String suiteId;

    @TableField("case_id")
    private String caseId;

    @TableField("epoch")
    private Integer epoch;

    @TableField("reviewer_user_id")
    private Long reviewerUserId;

    @TableField("reviewer_username")
    private String reviewerUsername;

    @TableField("human_pass")
    private Boolean humanPass;

    @TableField("human_score")
    private Double humanScore;

    @TableField("note")
    private String note;

    @TableField("judge_verdict")
    private String judgeVerdict;

    @TableField("judge_pass")
    private Boolean judgePass;

    @TableField("judge_source")
    private String judgeSource;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
