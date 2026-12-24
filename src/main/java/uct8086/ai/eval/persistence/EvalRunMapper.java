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
}
