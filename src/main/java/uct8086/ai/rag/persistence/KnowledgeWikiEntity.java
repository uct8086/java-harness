package uct8086.ai.rag.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Persistent LLM Wiki page ({@code harness_knowledge_wiki}). Wiki pages are a derived
 * layer compiled from knowledge chunks; {@code source_refs_json} records provenance and
 * {@code status} becomes {@code stale} when a referenced document/chunk changes.
 */
@Data
@TableName("harness_knowledge_wiki")
public class KnowledgeWikiEntity {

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

    @TableField("topic")
    private String topic;

    @TableField("summary")
    private String summary;

    @TableField("content")
    private String content;

    @TableField("source_refs_json")
    private String sourceRefsJson;

    @TableField("status")
    private String status;

    @TableField("version")
    private Integer version;

    @TableField("last_built_at")
    private LocalDateTime lastBuiltAt;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;

    /** Transient FULLTEXT relevance score returned by search queries (not a table column). */
    @TableField(exist = false)
    private Double score;
}
