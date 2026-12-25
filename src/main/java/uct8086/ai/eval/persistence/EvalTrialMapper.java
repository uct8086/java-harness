package uct8086.ai.eval.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface EvalTrialMapper extends BaseMapper<EvalTrialEntity> {

    @Select("""
            SELECT * FROM eval_trial
            WHERE run_id = #{runId}
            ORDER BY case_id ASC, epoch ASC
            """)
    List<EvalTrialEntity> findByRunId(@Param("runId") String runId);

    @Select("""
            SELECT * FROM eval_trial
            WHERE run_id = #{runId} AND case_id = #{caseId} AND epoch = #{epoch}
            LIMIT 1
            """)
    EvalTrialEntity findByKey(@Param("runId") String runId,
                              @Param("caseId") String caseId,
                              @Param("epoch") int epoch);

    @Select("""
            SELECT t.* FROM eval_trial t
            JOIN eval_run r ON r.id = t.run_id
            WHERE r.suite_id = #{suiteId}
            ORDER BY t.run_id ASC, t.case_id ASC, t.epoch ASC
            """)
    List<EvalTrialEntity> findBySuiteId(@Param("suiteId") String suiteId);
}
