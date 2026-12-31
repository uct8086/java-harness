package uct8086.ai.skills.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * MyBatis-Plus mapper for {@link SkillEntity}.
 */
@Mapper
public interface SkillMapper extends BaseMapper<SkillEntity> {

    @Select("SELECT * FROM harness_skill WHERE user_id = #{userId} ORDER BY name ASC")
    List<SkillEntity> findByUserIdOrderByNameAsc(@Param("userId") Long userId);

    /**
     * Raw {@code SELECT *} lookup (instead of a generated column list) so reads keep
     * working on a legacy schema before {@code migration_add_skills_v2.sql} is applied;
     * missing columns simply map to null and the registry falls back to metadata_json.
     */
    @Select("SELECT * FROM harness_skill WHERE user_id = #{userId} AND name = #{name} LIMIT 1")
    SkillEntity findByUserIdAndName(@Param("userId") Long userId, @Param("name") String name);
}
