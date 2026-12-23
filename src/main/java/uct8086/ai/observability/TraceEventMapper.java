package uct8086.ai.observability;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * MyBatis-Plus mapper for {@link TraceEventEntity}.
 */
@Mapper
public interface TraceEventMapper extends BaseMapper<TraceEventEntity> {

    @Select("SELECT * FROM harness_trace_event WHERE trace_id = #{traceId} ORDER BY id ASC")
    List<TraceEventEntity> findByTraceIdOrderByIdAsc(@Param("traceId") String traceId);

    @Select("""
            SELECT * FROM harness_trace_event
            WHERE session_id = #{sessionId}
            ORDER BY created_at DESC, id DESC
            LIMIT #{limit}
            """)
    List<TraceEventEntity> findBySessionIdOrderByCreatedAtDesc(@Param("sessionId") String sessionId,
                                                               @Param("limit") int limit);
}
