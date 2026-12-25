package uct8086.ai.core.tool;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * MyBatis-Plus mapper for {@link ToolInvocationEntity}.
 */
@Mapper
public interface ToolInvocationMapper extends BaseMapper<ToolInvocationEntity> {

    @Select("""
            SELECT * FROM harness_tool_invocation
            WHERE user_id = #{userId} AND idempotency_key = #{idempotencyKey}
            LIMIT 1
            """)
    ToolInvocationEntity findByUserIdAndIdempotencyKey(@Param("userId") Long userId,
                                                       @Param("idempotencyKey") String idempotencyKey);

    @Select("SELECT * FROM harness_tool_invocation WHERE run_id = #{runId} ORDER BY id ASC")
    List<ToolInvocationEntity> findByRunIdOrderByIdAsc(@Param("runId") String runId);

    @Select("""
            SELECT * FROM harness_tool_invocation
            WHERE session_id = #{sessionId}
            ORDER BY started_at DESC, id DESC
            LIMIT #{limit}
            """)
    List<ToolInvocationEntity> findBySessionIdOrderByStartedAtDesc(@Param("sessionId") String sessionId,
                                                                   @Param("limit") int limit);

    /** RUNNING rows older than {@code cutoff}, oldest first (stale journal cleanup). */
    @Select("""
            SELECT * FROM harness_tool_invocation
            WHERE status = 'RUNNING' AND started_at < #{cutoff}
            ORDER BY started_at ASC, id ASC
            LIMIT #{limit}
            """)
    List<ToolInvocationEntity> findStaleRunning(@Param("cutoff") LocalDateTime cutoff,
                                                @Param("limit") int limit);

    /**
     * Conditionally recover one stale RUNNING row as FAILED (keeps the audit row and any
     * existing result text; only updates the row if it is still RUNNING).
     */
    @Update("""
            UPDATE harness_tool_invocation
            SET status = #{status},
                error_type = #{errorType},
                result_text = COALESCE(result_text, #{resultText}),
                finished_at = #{finishedAt},
                duration_ms = #{durationMs}
            WHERE id = #{id} AND status = 'RUNNING'
            """)
    int markStaleRunningFailed(@Param("id") Long id,
                               @Param("status") String status,
                               @Param("errorType") String errorType,
                               @Param("resultText") String resultText,
                               @Param("finishedAt") LocalDateTime finishedAt,
                               @Param("durationMs") long durationMs);
}
