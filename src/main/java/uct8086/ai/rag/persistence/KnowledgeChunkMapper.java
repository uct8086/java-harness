package uct8086.ai.rag.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

/**
 * MyBatis-Plus mapper for {@link KnowledgeChunkEntity}. Sparse recall uses PostgreSQL
 * pg_trgm (word_similarity + ILIKE/LIKE) with a LIKE/keyword fallback; both always enforce document
 * permissions and active status in SQL.
 */
@Mapper
public interface KnowledgeChunkMapper extends BaseMapper<KnowledgeChunkEntity> {

    @Select("SELECT * FROM harness_knowledge_chunk WHERE document_id = #{documentId} ORDER BY level ASC, chunk_index ASC")
    List<KnowledgeChunkEntity> findByDocumentId(@Param("documentId") String documentId);

    @Select("""
            SELECT * FROM harness_knowledge_chunk
            WHERE document_id = #{documentId} AND level = 'child' AND status = 'active'
            ORDER BY chunk_index ASC
            """)
    List<KnowledgeChunkEntity> findChildrenByDocumentId(@Param("documentId") String documentId);

    @Delete("DELETE FROM harness_knowledge_chunk WHERE document_id = #{documentId}")
    int deleteByDocumentId(@Param("documentId") String documentId);

    @Select("""
            <script>
            SELECT * FROM harness_knowledge_chunk
            WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<KnowledgeChunkEntity> findByIds(@Param("ids") Collection<String> ids);

    @Select("""
            <script>
            SELECT c.* FROM harness_knowledge_chunk c
            JOIN harness_knowledge_document d ON d.id = c.document_id
            WHERE c.status = 'active'
              AND c.level = 'child'
              AND d.status = 'active'
              AND d.deleted_at IS NULL
              AND (d.visibility = 'shared' OR d.owner_user_id = #{userId})
              AND c.id IN
              <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
              <if test="collection != null and collection != ''">
                AND d.collection = #{collection}
              </if>
              <if test="documentId != null and documentId != ''">
                AND c.document_id = #{documentId}
              </if>
            </script>
            """)
    List<KnowledgeChunkEntity> findVisibleByIds(@Param("userId") Long userId,
                                                @Param("ids") Collection<String> ids,
                                                @Param("collection") String collection,
                                                @Param("documentId") String documentId);

    @Select("""
            SELECT c.* FROM harness_knowledge_chunk c
            JOIN harness_knowledge_document d ON d.id = c.document_id
            WHERE c.id = #{chunkId}
              AND c.status = 'active'
              AND d.status = 'active'
              AND d.deleted_at IS NULL
              AND (d.visibility = 'shared' OR d.owner_user_id = #{userId})
            """)
    KnowledgeChunkEntity findVisibleById(@Param("userId") Long userId, @Param("chunkId") String chunkId);

    @Select("""
            <script>
            SELECT c.* FROM harness_knowledge_chunk c
            JOIN harness_knowledge_document d ON d.id = c.document_id
            WHERE c.level = 'child'
              AND c.status = 'active'
              AND d.status = 'active'
              AND d.deleted_at IS NULL
              AND (d.visibility = 'shared' OR d.owner_user_id = #{userId})
              <if test="collection != null and collection != ''">
                AND d.collection = #{collection}
              </if>
              <if test="documentId != null and documentId != ''">
                AND c.document_id = #{documentId}
              </if>
              AND (
                LOWER(COALESCE(c.title, '') || ' ' || COALESCE(c.content, ''))
                    LIKE CONCAT('%', LOWER(#{query}), '%')
                OR word_similarity(
                    LOWER(#{query}),
                    LOWER(COALESCE(c.title, '') || ' ' || COALESCE(c.content, ''))
                ) >= 0.35
              )
            ORDER BY GREATEST(
                CASE WHEN LOWER(COALESCE(c.title, '')) LIKE CONCAT('%', LOWER(#{query}), '%') THEN 1.0 ELSE 0.0 END,
                CASE WHEN LOWER(COALESCE(c.content, '')) LIKE CONCAT('%', LOWER(#{query}), '%') THEN 0.9 ELSE 0.0 END,
                word_similarity(
                    LOWER(#{query}),
                    LOWER(COALESCE(c.title, '') || ' ' || COALESCE(c.content, ''))
                )
            ) DESC, c.chunk_index ASC
            LIMIT #{limit}
            </script>
            """)
    List<KnowledgeChunkEntity> searchFulltext(@Param("userId") Long userId,
                                              @Param("query") String query,
                                              @Param("collection") String collection,
                                              @Param("documentId") String documentId,
                                              @Param("limit") int limit);

    @Select("""
            <script>
            SELECT c.* FROM harness_knowledge_chunk c
            JOIN harness_knowledge_document d ON d.id = c.document_id
            WHERE c.level = 'child'
              AND c.status = 'active'
              AND d.status = 'active'
              AND d.deleted_at IS NULL
              AND (d.visibility = 'shared' OR d.owner_user_id = #{userId})
              <if test="collection != null and collection != ''">
                AND d.collection = #{collection}
              </if>
              <if test="documentId != null and documentId != ''">
                AND c.document_id = #{documentId}
              </if>
              AND (
                <foreach collection="keywords" item="kw" separator=" OR ">
                  LOWER(c.content) LIKE CONCAT('%', LOWER(#{kw}), '%')
                  OR LOWER(COALESCE(c.title, '')) LIKE CONCAT('%', LOWER(#{kw}), '%')
                </foreach>
              )
            ORDER BY c.chunk_index ASC
            LIMIT #{limit}
            </script>
            """)
    List<KnowledgeChunkEntity> searchByLike(@Param("userId") Long userId,
                                            @Param("keywords") List<String> keywords,
                                            @Param("collection") String collection,
                                            @Param("documentId") String documentId,
                                            @Param("limit") int limit);
}
