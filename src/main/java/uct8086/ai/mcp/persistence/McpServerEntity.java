package uct8086.ai.mcp.persistence;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Persistent MCP server configuration ({@code harness_mcp_server}), scoped per user.
 */
@Data
@TableName("harness_mcp_server")
public class McpServerEntity {

    @TableId(value = "id", type = IdType.INPUT)
    private String id;

    @TableField("user_id")
    private Long userId;

    @TableField("name")
    private String name;

    @TableField("type")
    private String type;

    /** Reserved command field; nullable, so allow clearing on update. */
    @TableField(value = "command", updateStrategy = FieldStrategy.ALWAYS)
    private String command;

    /** JSON-serialized {@code List<String>} args; nullable, allow clearing on update. */
    @TableField(value = "args_json", updateStrategy = FieldStrategy.ALWAYS)
    private String argsJson;

    /** Service URL; nullable, so allow clearing on update. */
    @TableField(value = "url", updateStrategy = FieldStrategy.ALWAYS)
    private String url;

    @TableField("enabled")
    private Boolean enabled;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
