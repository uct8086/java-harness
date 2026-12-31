package uct8086.ai.eval.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** MyBatis-Plus mapper for {@code eval_canary_event} (recent list / latest / cooldown anchor). */
@Mapper
public interface EvalCanaryEventMapper extends BaseMapper<EvalCanaryEventEntity> {

    @Select("""
            SELECT * FROM eval_canary_event
            ORDER BY created_at DESC, id DESC
            LIMIT #{limit}
            """)
    List<EvalCanaryEventEntity> findRecent(@Param("limit") int limit);

    @Select("""
            SELECT * FROM eval_canary_event
            ORDER BY created_at DESC, id DESC
            LIMIT 1
            """)
    EvalCanaryEventEntity findLatest();

    /**
     * Latest alert row for a suite whose webhook was actually attempted (SENT/FAILED).
     * DISABLED and COOLDOWN rows do not start or extend the cooldown window.
     */
    @Select("""
            SELECT * FROM eval_canary_event
            WHERE suite_id = #{suiteId}
              AND alert_triggered = TRUE
              AND webhook_status IN ('SENT', 'FAILED')
            ORDER BY created_at DESC, id DESC
            LIMIT 1
            """)
    EvalCanaryEventEntity findLatestAlertAnchor(@Param("suiteId") String suiteId);
}
