package uct8086.ai.skills.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Persistent representation of a user-owned skill.
 */
@Data
@TableName("harness_skill")
public class SkillEntity {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("user_id")
    private Long userId;

    @TableField("name")
    private String name;

    @TableField("description")
    private String description;

    @TableField("content")
    private String content;

    /** JSON-serialized {@code Map<String,String>} metadata. */
    @TableField("metadata_json")
    private String metadataJson;

    /** Trigger scenario ("when to use"), v2 column; null on legacy rows. */
    @TableField("when_to_use")
    private String whenToUse;

    /** Negative boundary ("when NOT to use"), v2 column; null on legacy rows. */
    @TableField(value = "when_not_to_use", updateStrategy = FieldStrategy.ALWAYS)
    private String whenNotToUse;

    /** Skill Tree category, v2 column; null on legacy rows. */
    @TableField("category")
    private String category;

    /** Skill Tree subcategory, v2 column; null on legacy rows. */
    @TableField("subcategory")
    private String subcategory;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
