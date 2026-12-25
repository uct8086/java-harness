package uct8086.ai.eval.persistence;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * MyBatis mapper for {@code eval_judge_review}. Uses explicit statements (no
 * BaseMapper) so the unique one-row-per-trial upsert semantics and tests stay simple.
 */
@Mapper
public interface EvalJudgeReviewMapper {

    @Select("""
            SELECT * FROM eval_judge_review
            WHERE trial_id = #{trialId}
            LIMIT 1
            """)
    EvalJudgeReviewEntity findByTrialId(@Param("trialId") String trialId);

    @Select("""
            SELECT * FROM eval_judge_review
            WHERE run_id = #{runId}
            ORDER BY created_at ASC, id ASC
            """)
    List<EvalJudgeReviewEntity> findByRunId(@Param("runId") String runId);

    @Select("""
            SELECT * FROM eval_judge_review
            WHERE suite_id = #{suiteId}
            ORDER BY created_at ASC, id ASC
            """)
    List<EvalJudgeReviewEntity> findBySuiteId(@Param("suiteId") String suiteId);

    @Insert("""
            INSERT INTO eval_judge_review
                (id, trial_id, run_id, suite_id, case_id, epoch,
                 reviewer_user_id, reviewer_username, human_pass, human_score, note,
                 judge_verdict, judge_pass, judge_source, created_at, updated_at)
            VALUES
                (#{id}, #{trialId}, #{runId}, #{suiteId}, #{caseId}, #{epoch},
                 #{reviewerUserId}, #{reviewerUsername}, #{humanPass}, #{humanScore}, #{note},
                 #{judgeVerdict}, #{judgePass}, #{judgeSource}, #{createdAt}, #{updatedAt})
            """)
    int insertRow(EvalJudgeReviewEntity entity);

    @Update("""
            UPDATE eval_judge_review SET
                trial_id = #{trialId},
                run_id = #{runId},
                suite_id = #{suiteId},
                case_id = #{caseId},
                epoch = #{epoch},
                reviewer_user_id = #{reviewerUserId},
                reviewer_username = #{reviewerUsername},
                human_pass = #{humanPass},
                human_score = #{humanScore},
                note = #{note},
                judge_verdict = #{judgeVerdict},
                judge_pass = #{judgePass},
                judge_source = #{judgeSource},
                updated_at = #{updatedAt}
            WHERE id = #{id}
            """)
    int updateRow(EvalJudgeReviewEntity entity);

    @Delete("""
            DELETE FROM eval_judge_review
            WHERE trial_id = #{trialId}
            """)
    int deleteByTrialId(@Param("trialId") String trialId);
}
