package uct8086.ai.memory.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * MyBatis-Plus mapper for {@link MemoryEntity}.
 *
 * <p>Legacy queries return only active rows (v1 default {@code status='active'} for both old
 * and new rows). Mutations used by forget/restore/supersede/merge are explicit SQL statements
 * so they are easy to audit and mock in unit tests.
 */
@Mapper
public interface MemoryMapper extends BaseMapper<MemoryEntity> {

    @Select("SELECT * FROM harness_memory WHERE user_id = #{userId} AND status = 'active' AND deleted_at IS NULL ORDER BY created_at ASC")
    List<MemoryEntity> findByUserIdOrderByCreatedAtAsc(@Param("userId") Long userId);

    @Select("SELECT * FROM harness_memory WHERE user_id = #{userId} AND category = #{category} AND status = 'active' AND deleted_at IS NULL ORDER BY created_at ASC")
    List<MemoryEntity> findByUserIdAndCategoryOrderByCreatedAtAsc(@Param("userId") Long userId,
                                                                  @Param("category") String category);

    @Select("""
            SELECT * FROM harness_memory
            WHERE user_id = #{userId}
              AND status = 'active'
              AND deleted_at IS NULL
              AND (LOWER(content) LIKE CONCAT('%', LOWER(#{keyword}), '%')
                   OR LOWER(category) LIKE CONCAT('%', LOWER(#{keyword}), '%')
                   OR LOWER(COALESCE(kind, '')) LIKE CONCAT('%', LOWER(#{keyword}), '%'))
            ORDER BY created_at ASC
            """)
    List<MemoryEntity> searchByUserId(@Param("userId") Long userId, @Param("keyword") String keyword);

    /**
     * Token-recall query: active rows for the given user matching ANY of the supplied
     * tokens in content/category/kind (case-insensitive substring match).
     *
     * <p>Callers must pass already-sanitized tokens (character whitelist) with LIKE
     * wildcards ({@code %}, {@code _}, {@code \}) escaped, and a bounded {@code limit} to
     * keep the predicate and result set small.
     */
    @Select("""
            <script>
            SELECT * FROM harness_memory
            WHERE user_id = #{userId}
              AND status = 'active'
              AND deleted_at IS NULL
              AND (
                <foreach collection="tokens" item="t" separator=" OR ">
                  LOWER(content) LIKE CONCAT('%', LOWER(#{t}), '%')
                  OR LOWER(category) LIKE CONCAT('%', LOWER(#{t}), '%')
                  OR LOWER(COALESCE(kind, '')) LIKE CONCAT('%', LOWER(#{t}), '%')
                </foreach>
              )
            ORDER BY created_at ASC
            LIMIT #{limit}
            </script>
            """)
    List<MemoryEntity> searchByTokens(@Param("userId") Long userId,
                                      @Param("tokens") List<String> tokens,
                                      @Param("limit") int limit);

    /**
     * Active rows ordered by injection priority (verified first, then importance, then recency).
     */
    @Select("""
            SELECT * FROM harness_memory
            WHERE user_id = #{userId} AND status = 'active' AND deleted_at IS NULL
            ORDER BY verified DESC, importance DESC, updated_at DESC, created_at DESC
            """)
    List<MemoryEntity> findActiveByUserIdOrderByPriority(@Param("userId") Long userId);

    /**
     * Active rows for the given user sharing a content hash (dedupe candidates, best first).
     */
    @Select("""
            SELECT * FROM harness_memory
            WHERE user_id = #{userId} AND content_hash = #{contentHash}
              AND status = 'active' AND deleted_at IS NULL
            ORDER BY verified DESC, importance DESC, created_at ASC
            """)
    List<MemoryEntity> findActiveByUserIdAndContentHash(@Param("userId") Long userId,
                                                        @Param("contentHash") String contentHash);

    /** Soft-delete (forget): keep the row for audit/history, mark forgotten and close validity. */
    @Update("""
            UPDATE harness_memory
            SET status = 'forgotten',
                deleted_at = COALESCE(deleted_at, #{now}),
                valid_to = COALESCE(valid_to, #{now}),
                updated_at = #{now}
            WHERE user_id = #{userId} AND id = #{id} AND status <> 'forgotten'
            """)
    int markForgotten(@Param("userId") Long userId, @Param("id") String id, @Param("now") LocalDateTime now);

    /** Supersede an old row (non-silent conflict handling). */
    @Update("""
            UPDATE harness_memory
            SET status = 'superseded',
                valid_to = COALESCE(valid_to, #{now}),
                updated_at = #{now}
            WHERE user_id = #{userId} AND id = #{id} AND status = 'active'
            """)
    int markSuperseded(@Param("userId") Long userId, @Param("id") String id, @Param("now") LocalDateTime now);

    /** Restore a forgotten/superseded row back to active. */
    @Update("""
            UPDATE harness_memory
            SET status = 'active',
                deleted_at = NULL,
                valid_to = NULL,
                updated_at = #{now}
            WHERE user_id = #{userId} AND id = #{id}
            """)
    int markRestored(@Param("userId") Long userId, @Param("id") String id, @Param("now") LocalDateTime now);

    /** Track memory retrieval usage; failures are logged and never block search. */
    @Update("""
            UPDATE harness_memory
            SET access_count = access_count + 1,
                last_accessed_at = #{at}
            WHERE user_id = #{userId} AND id = #{id}
            """)
    int incrementAccess(@Param("userId") Long userId, @Param("id") String id, @Param("at") LocalDateTime at);
}
