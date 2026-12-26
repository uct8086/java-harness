package uct8086.ai.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * MyBatis-Plus mapper for {@link SessionSummaryEntity}.
 *
 * <p>All queries are scoped by {@code user_id + session_id} so summaries never leak
 * across users or sessions. Missing table / DB errors are handled by
 * {@code SessionSummaryService} (warn + degrade, never block chat).
 */
@Mapper
public interface SessionSummaryMapper extends BaseMapper<SessionSummaryEntity> {

    @Select("""
            SELECT * FROM harness_session_summary
            WHERE user_id = #{userId} AND session_id = #{sessionId}
            ORDER BY version DESC LIMIT 1
            """)
    SessionSummaryEntity findLatest(@Param("userId") Long userId,
                                    @Param("sessionId") String sessionId);

    @Select("""
            SELECT * FROM harness_session_summary
            WHERE user_id = #{userId} AND session_id = #{sessionId}
            ORDER BY version DESC LIMIT #{limit}
            """)
    List<SessionSummaryEntity> findVersions(@Param("userId") Long userId,
                                            @Param("sessionId") String sessionId,
                                            @Param("limit") int limit);
}
