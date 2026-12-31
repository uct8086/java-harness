package uct8086.ai.rag.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * MyBatis-Plus mapper for {@link KnowledgeWikiEntity}. All visibility filters
 * ({@code visibility='shared' OR owner_user_id=#{userId}}) and active/archived states are
 * pushed into SQL.
 */
@Mapper
public interface KnowledgeWikiMapper extends BaseMapper<KnowledgeWikiEntity> {

    @Select("""
            SELECT * FROM harness_knowledge_wiki
            WHERE id = #{id}
              AND (visibility = 'shared' OR owner_user_id = #{userId})
              AND status <> 'archived'
            """)
    KnowledgeWikiEntity findVisibleById(@Param("userId") Long userId, @Param("id") String id);

    @Select("""
            <script>
            SELECT * FROM harness_knowledge_wiki
            WHERE (visibility = 'shared' OR owner_user_id = #{userId})
              <if test="status != null and status != ''">
                AND status = #{status}
              </if>
              <if test="status == null or status == ''">
                AND status &lt;&gt; 'archived'
              </if>
              <if test="collection != null and collection != ''">
                AND collection = #{collection}
              </if>
              <if test="topic != null and topic != ''">
                AND LOWER(COALESCE(topic, '')) LIKE CONCAT('%', LOWER(#{topic}), '%')
              </if>
            ORDER BY updated_at DESC, created_at DESC
            </script>
            """)
    List<KnowledgeWikiEntity> findVisible(@Param("userId") Long userId,
                                          @Param("status") String status,
                                          @Param("collection") String collection,
                                          @Param("topic") String topic);

    @Select("""
            SELECT * FROM harness_knowledge_wiki
            WHERE title = #{title}
              AND status <> 'archived'
              AND (visibility = 'shared' OR owner_user_id = #{userId})
            ORDER BY (status = 'active') DESC, updated_at DESC, created_at DESC
            LIMIT 1
            """)
    KnowledgeWikiEntity findVisibleByTitle(@Param("userId") Long userId, @Param("title") String title);

    @Select("""
            SELECT w.*,
                   GREATEST(
                       CASE WHEN LOWER(COALESCE(w.title, '')) LIKE CONCAT('%', LOWER(#{query}), '%') THEN 1.0 ELSE 0.0 END,
                       CASE WHEN LOWER(COALESCE(w.topic, '')) LIKE CONCAT('%', LOWER(#{query}), '%') THEN 0.95 ELSE 0.0 END,
                       CASE WHEN LOWER(COALESCE(w.summary, '')) LIKE CONCAT('%', LOWER(#{query}), '%') THEN 0.9 ELSE 0.0 END,
                       CASE WHEN LOWER(COALESCE(w.content, '')) LIKE CONCAT('%', LOWER(#{query}), '%') THEN 0.85 ELSE 0.0 END,
                       word_similarity(
                           LOWER(#{query}),
                           LOWER(COALESCE(w.title, '') || ' ' || COALESCE(w.topic, '') || ' '
                               || COALESCE(w.summary, '') || ' ' || COALESCE(w.content, ''))
                       )
                   ) AS score
            FROM harness_knowledge_wiki w
            WHERE w.status = 'active'
              AND (w.visibility = 'shared' OR w.owner_user_id = #{userId})
              AND (
                LOWER(COALESCE(w.title, '') || ' ' || COALESCE(w.topic, '') || ' '
                    || COALESCE(w.summary, '') || ' ' || COALESCE(w.content, ''))
                    LIKE CONCAT('%', LOWER(#{query}), '%')
                OR word_similarity(
                    LOWER(#{query}),
                    LOWER(COALESCE(w.title, '') || ' ' || COALESCE(w.topic, '') || ' '
                        || COALESCE(w.summary, '') || ' ' || COALESCE(w.content, ''))
                ) >= 0.35
              )
            ORDER BY score DESC, w.updated_at DESC
            LIMIT #{limit}
            """)
    List<KnowledgeWikiEntity> searchFulltext(@Param("userId") Long userId,
                                             @Param("query") String query,
                                             @Param("limit") int limit);

    @Select("""
            <script>
            SELECT w.* FROM harness_knowledge_wiki w
            WHERE w.status = 'active'
              AND (w.visibility = 'shared' OR w.owner_user_id = #{userId})
              AND (
                <foreach collection="keywords" item="kw" separator=" OR ">
                  LOWER(COALESCE(w.title, '')) LIKE CONCAT('%', LOWER(#{kw}), '%')
                  OR LOWER(COALESCE(w.topic, '')) LIKE CONCAT('%', LOWER(#{kw}), '%')
                  OR LOWER(COALESCE(w.summary, '')) LIKE CONCAT('%', LOWER(#{kw}), '%')
                  OR LOWER(COALESCE(w.content, '')) LIKE CONCAT('%', LOWER(#{kw}), '%')
                </foreach>
              )
            ORDER BY w.updated_at DESC, w.created_at DESC
            LIMIT #{limit}
            </script>
            """)
    List<KnowledgeWikiEntity> searchLike(@Param("userId") Long userId,
                                         @Param("keywords") List<String> keywords,
                                         @Param("limit") int limit);

    @Select("SELECT * FROM harness_knowledge_wiki WHERE status = 'active' ORDER BY updated_at DESC")
    List<KnowledgeWikiEntity> findAllActive();

    @Select("""
            SELECT * FROM harness_knowledge_wiki
            WHERE status = 'stale'
            ORDER BY updated_at ASC
            LIMIT #{limit}
            """)
    List<KnowledgeWikiEntity> findStaleLimited(@Param("limit") int limit);

    @Update("""
            UPDATE harness_knowledge_wiki
            SET status = 'archived', updated_at = #{now}
            WHERE id = #{id} AND status <> 'archived'
            """)
    int markArchived(@Param("id") String id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE harness_knowledge_wiki
            SET status = 'stale', updated_at = #{now}
            WHERE id = #{id} AND status = 'active'
            """)
    int markStale(@Param("id") String id, @Param("now") LocalDateTime now);
}
