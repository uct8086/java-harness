package uct8086.ai.rag.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Persistent knowledge document ({@code harness_knowledge_document}), the truth source for
 * RAG metadata, content, permissions and lifecycle status.
 */
@Data
@TableName("harness_knowledge_document")
public class KnowledgeDocumentEntity {

    @TableId(value = "id", type = IdType.INPUT)
    private String id;

    @TableField("owner_user_id")
    private Long ownerUserId;

    @TableField("visibility")
    private String visibility;

    @TableField("collection")
    private String collection;

    @TableField("title")
    private String title;

    @TableField("source_type")
    private String sourceType;

    @TableField("source_ref")
    private String sourceRef;

    @TableField("mime_type")
    private String mimeType;

    @TableField("content")
    private String content;

    @TableField("content_hash")
    private String contentHash;

    @TableField("version")
    private Integer version;

    @TableField("status")
    private String status;

    @TableField("chunk_count")
    private Integer chunkCount;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;

    @TableField("deleted_at")
    private LocalDateTime deletedAt;
}
