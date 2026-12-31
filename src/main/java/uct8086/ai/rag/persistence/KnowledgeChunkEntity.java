package uct8086.ai.rag.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Persistent knowledge chunk ({@code harness_knowledge_chunk}). Row {@code level=child}
 * is the indexed retrieval unit (its id is the pgvector document id); {@code level=parent}
 * rows are never vectorized and only provide Small-to-Big context.
 */
@Data
@TableName("harness_knowledge_chunk")
public class KnowledgeChunkEntity {

    @TableId(value = "id", type = IdType.INPUT)
    private String id;

    @TableField("document_id")
    private String documentId;

    @TableField("owner_user_id")
    private Long ownerUserId;

    @TableField("chunk_index")
    private Integer chunkIndex;

    @TableField("parent_id")
    private String parentId;

    @TableField("level")
    private String level;

    @TableField("content")
    private String content;

    @TableField("content_hash")
    private String contentHash;

    @TableField("char_count")
    private Integer charCount;

    @TableField("token_estimate")
    private Integer tokenEstimate;

    @TableField("title")
    private String title;

    @TableField("section_path")
    private String sectionPath;

    @TableField("metadata_json")
    private String metadataJson;

    @TableField("embedding_model")
    private String embeddingModel;

    @TableField("embedding_version")
    private String embeddingVersion;

    @TableField("status")
    private String status;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
