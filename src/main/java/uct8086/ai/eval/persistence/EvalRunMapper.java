package uct8086.ai.eval.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface EvalRunMapper extends BaseMapper<EvalRunEntity> {

    @Select("""
            SELECT * FROM eval_run
            ORDER BY created_at DESC, id DESC
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<EvalRunEntity> findRecent(@Param("limit") int limit, @Param("offset") int offset);

    @Select("""
            SELECT * FROM eval_run
            WHERE suite_id = #{suiteId}
              AND status = 'COMPLETED'
              AND id <> #{excludeRunId}
              AND created_at <= #{createdAt}
            ORDER BY created_at DESC, id DESC
            LIMIT 1
            """)
    EvalRunEntity findLatestCompletedBaseline(@Param("suiteId") String suiteId,
                                              @Param("excludeRunId") String excludeRunId,
                                              @Param("createdAt") LocalDateTime createdAt);

    @Select("""
            SELECT * FROM eval_run
            WHERE experiment_id = #{experimentId}
            ORDER BY created_at ASC, id ASC
            """)
    List<EvalRunEntity> findByExperimentId(@Param("experimentId") String experimentId);

    @Select("""
            <script>
            SELECT * FROM eval_run
            WHERE experiment_id IS NOT NULL
            <if test="suiteId != null and suiteId != ''">
              AND suite_id = #{suiteId}
            </if>
            ORDER BY created_at DESC, id DESC
            </script>
            """)
    List<EvalRunEntity> findExperimentRuns(@Param("suiteId") String suiteId);
}
