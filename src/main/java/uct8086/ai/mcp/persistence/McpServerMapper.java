package uct8086.ai.mcp.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * MyBatis-Plus mapper for {@link McpServerEntity} ({@code harness_mcp_server}).
 * All queries are scoped by {@code user_id}.
 */
@Mapper
public interface McpServerMapper extends BaseMapper<McpServerEntity> {

    @Select("SELECT * FROM harness_mcp_server WHERE user_id = #{userId} ORDER BY name ASC, id ASC")
    List<McpServerEntity> findByUserIdOrderByNameAsc(@Param("userId") Long userId);

    @Select("SELECT * FROM harness_mcp_server WHERE user_id = #{userId} AND id = #{id} LIMIT 1")
    McpServerEntity findByUserIdAndId(@Param("userId") Long userId, @Param("id") String id);

    @Delete("DELETE FROM harness_mcp_server WHERE user_id = #{userId} AND id = #{id}")
    int deleteByUserIdAndId(@Param("userId") Long userId, @Param("id") String id);
}
