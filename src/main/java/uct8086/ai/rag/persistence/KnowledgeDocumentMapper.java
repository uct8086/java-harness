package uct8086.ai.rag.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/**
 * MyBatis-Plus mapper for {@link KnowledgeDocumentEntity}. Permission filters
 * ({@code visibility='shared' OR owner_user_id=#{userId}}) and {@code status='active'}
 * are pushed into SQL.
 */
@Mapper
public interface KnowledgeDocumentMapper extends BaseMapper<KnowledgeDocumentEntity> {

    @Select("""
            SELECT * FROM harness_knowledge_document
            WHERE owner_user_id = #{ownerUserId}
              AND content_hash = #{contentHash}
              AND status = 'active'
              AND deleted_at IS NULL
            ORDER BY created_at ASC
            LIMIT 1
            """)
    KnowledgeDocumentEntity findActiveByOwnerAndHash(@Param("ownerUserId") Long ownerUserId,
                                                     @Param("contentHash") String contentHash);

    @Select("""
            SELECT * FROM harness_knowledge_document
            WHERE content_hash = #{contentHash}
              AND status = 'active'
              AND deleted_at IS NULL
            ORDER BY created_at ASC
            LIMIT 1
            """)
    KnowledgeDocumentEntity findActiveByContentHash(@Param("contentHash") String contentHash);

    @Select("""
            SELECT * FROM harness_knowledge_document
            WHERE id = #{id}
              AND status = 'active'
              AND deleted_at IS NULL
              AND (visibility = 'shared' OR owner_user_id = #{userId})
            """)
    KnowledgeDocumentEntity findVisibleById(@Param("id") String id, @Param("userId") Long userId);

    @Select("""
            <script>
            SELECT * FROM harness_knowledge_document
            WHERE status = 'active'
              AND deleted_at IS NULL
              AND (visibility = 'shared' OR owner_user_id = #{userId})
              <if test="collection != null and collection != ''">
                AND collection = #{collection}
              </if>
            ORDER BY updated_at DESC, created_at DESC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<KnowledgeDocumentEntity> findVisible(@Param("userId") Long userId,
                                              @Param("collection") String collection,
                                              @Param("limit") int limit,
                                              @Param("offset") int offset);

    @Select("""
            <script>
            SELECT COUNT(*) FROM harness_knowledge_document
            WHERE status = 'active'
              AND deleted_at IS NULL
              AND (visibility = 'shared' OR owner_user_id = #{userId})
              <if test="collection != null and collection != ''">
                AND collection = #{collection}
              </if>
            </script>
            """)
    long countVisible(@Param("userId") Long userId, @Param("collection") String collection);

    @Select("""
            <script>
            SELECT * FROM harness_knowledge_document
            WHERE status = 'active'
              AND deleted_at IS NULL
              AND (visibility = 'shared' OR owner_user_id = #{userId})
              AND id IN
              <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<KnowledgeDocumentEntity> findVisibleByIds(@Param("userId") Long userId,
                                                   @Param("ids") Collection<String> ids);

    @Update("""
            UPDATE harness_knowledge_document
            SET status = 'deleted', deleted_at = #{now}, updated_at = #{now}
            WHERE id = #{id} AND deleted_at IS NULL
            """)
    int markDeleted(@Param("id") String id, @Param("now") LocalDateTime now);

    /**
     * Active documents eligible for a vector backfill/rebuild for one user: documents
     * owned by the user plus legacy owner-less shared documents. Optional collection filter.
     */
    @Select("""
            <script>
            SELECT * FROM harness_knowledge_document
            WHERE status = 'active'
              AND deleted_at IS NULL
              AND (owner_user_id = #{ownerUserId} OR owner_user_id IS NULL)
              <if test="collection != null and collection != ''">
                AND collection = #{collection}
              </if>
            ORDER BY created_at ASC
            </script>
            """)
    List<KnowledgeDocumentEntity> findActiveForRebuild(@Param("ownerUserId") Long ownerUserId,
                                                       @Param("collection") String collection);
}
