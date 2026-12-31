package uct8086.ai.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * MyBatis-Plus mapper for {@link SessionEntity}.
 */
@Mapper
public interface SessionMapper extends BaseMapper<SessionEntity> {

    @Select("SELECT * FROM harness_session WHERE user_id = #{userId} AND internal = FALSE ORDER BY updated_at DESC")
    List<SessionEntity> findByUserIdOrderByUpdatedAtDesc(@Param("userId") Long userId);

    @Select("SELECT * FROM harness_session WHERE user_id = #{userId} AND internal = FALSE ORDER BY updated_at DESC LIMIT #{limit} OFFSET #{offset}")
    List<SessionEntity> findByUserIdOrderByUpdatedAtDescPaged(@Param("userId") Long userId,
                                                              @Param("offset") long offset,
                                                              @Param("limit") int limit);

    /** Update only {@code state_json} (structured conversation state) for a session. */
    @Update("UPDATE harness_session SET state_json = #{stateJson} WHERE id = #{id}")
    int updateStateJson(@Param("id") String id, @Param("stateJson") String stateJson);
}
