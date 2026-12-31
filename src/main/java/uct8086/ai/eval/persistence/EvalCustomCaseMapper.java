package uct8086.ai.eval.persistence;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * MyBatis mapper for {@code eval_custom_case}. The table has a composite primary key
 * ({@code suite_id}, {@code case_id}), so reads/writes use explicit statements instead
 * of {@code selectById}/{@code updateById}.
 */
@Mapper
public interface EvalCustomCaseMapper {

    @Select("""
            SELECT * FROM eval_custom_case
            WHERE suite_id = #{suiteId} AND case_id = #{caseId}
            LIMIT 1
            """)
    EvalCustomCaseEntity findOne(@Param("suiteId") String suiteId,
                                 @Param("caseId") String caseId);

    @Select("""
            SELECT * FROM eval_custom_case
            ORDER BY suite_id ASC, created_at ASC, case_id ASC
            """)
    List<EvalCustomCaseEntity> findAllOrdered();

    @Select("""
            SELECT * FROM eval_custom_case
            WHERE enabled = TRUE
            ORDER BY suite_id ASC, created_at ASC, case_id ASC
            """)
    List<EvalCustomCaseEntity> findEnabled();

    @Select("""
            SELECT * FROM eval_custom_case
            WHERE suite_id = #{suiteId}
            ORDER BY created_at ASC, case_id ASC
            """)
    List<EvalCustomCaseEntity> findBySuiteId(@Param("suiteId") String suiteId);

    @Insert("""
            INSERT INTO eval_custom_case
                (suite_id, case_id, version, case_json, enabled,
                 source_trace_id, source_session_id, source_trial_id,
                 created_by, created_at, updated_at)
            VALUES
                (#{suiteId}, #{caseId}, #{version}, #{caseJson}, #{enabled},
                 #{sourceTraceId}, #{sourceSessionId}, #{sourceTrialId},
                 #{createdBy}, #{createdAt}, #{updatedAt})
            """)
    int insertRow(EvalCustomCaseEntity entity);

    @Update("""
            UPDATE eval_custom_case SET
                version = #{version},
                case_json = #{caseJson},
                enabled = #{enabled},
                source_trace_id = #{sourceTraceId},
                source_session_id = #{sourceSessionId},
                source_trial_id = #{sourceTrialId},
                created_by = #{createdBy},
                updated_at = #{updatedAt}
            WHERE suite_id = #{suiteId} AND case_id = #{caseId}
            """)
    int updateRow(EvalCustomCaseEntity entity);

    @Delete("""
            DELETE FROM eval_custom_case
            WHERE suite_id = #{suiteId} AND case_id = #{caseId}
            """)
    int deleteOne(@Param("suiteId") String suiteId, @Param("caseId") String caseId);
}
