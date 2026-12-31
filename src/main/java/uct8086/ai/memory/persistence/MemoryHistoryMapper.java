package uct8086.ai.memory.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * MyBatis-Plus mapper for {@link MemoryHistoryEntity} (append-only memory audit history).
 */
@Mapper
public interface MemoryHistoryMapper extends BaseMapper<MemoryHistoryEntity> {

    @Select("""
            SELECT * FROM harness_memory_history
            WHERE user_id = #{userId} AND memory_id = #{memoryId}
            ORDER BY created_at DESC, id DESC
            """)
    List<MemoryHistoryEntity> findByUserIdAndMemoryIdOrderByCreatedAtDesc(@Param("userId") Long userId,
                                                                           @Param("memoryId") String memoryId);

    @Select("""
            SELECT * FROM harness_memory_history
            WHERE user_id = #{userId}
            ORDER BY created_at DESC, id DESC
            LIMIT #{limit}
            """)
    List<MemoryHistoryEntity> findRecentByUserId(@Param("userId") Long userId, @Param("limit") int limit);
}
