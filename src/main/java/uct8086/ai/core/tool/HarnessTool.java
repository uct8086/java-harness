package uct8086.ai.core.tool;

import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.model.ToolDescriptor;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import java.util.Map;

/**
 * Core tool interface for the agent harness.
 * Maps to OpenHarness's BaseTool pattern.
 *
 * <p>Every tool has:
 * <ul>
 *   <li>A unique name for identification</li>
 *   <li>A description for the model to understand when to use it</li>
 *   <li>A category for grouping</li>
 *   <li>Permission integration (checked before every execution)</li>
 *   <li>Hook support (PreToolUse/PostToolUse lifecycle events)</li>
 * </ul>
 */
public interface HarnessTool {

    /**
     * Unique tool name used by the model to call the tool.
     */
    String getName();

    /**
     * Description for the tool, used by the model to understand when and how to use it.
     */
    String getDescription();

    /**
     * Category of the tool.
     */
    ToolCategory getCategory();

    /**
     * Whether this tool only reads data (no side effects).
     * Server-side permission enforcement uses this declaration: in READ_ONLY mode only
     * tools that declare {@code true} are allowed, and in PLAN_MODE all tools are denied.
     * Tools that cannot be confirmed read-only must keep the default {@code false}.
     */
    default boolean isReadOnly() {
        return false;
    }

    /**
     * Whether this tool requires explicit user approval in DEFAULT permission mode.
     * Server-side metadata only (model arguments are never trusted). Defaults to
     * "every non-read-only tool needs approval" so write/execute tools such as
     * {@code bash}, {@code write_file} and unknown/MCP callbacks are covered
     * automatically; read-only tools are exempt. Individual tools may override this
     * policy only deliberately (documented in docs/configuration.md).
     */
    default boolean requiresApproval() {
        return !isReadOnly();
    }

    /**
     * Get the tool descriptor for registration and discovery.
     */
    default ToolDescriptor toDescriptor() {
        return new ToolDescriptor(getName(), getDescription(), getCategory(), isReadOnly());
    }

    /**
     * Optional strict JSON Schema for this tool's input arguments.
     *
     * <p>Used both for the model-facing tool definition and for pre-execution input
     * validation. Returning {@code null} (the default) keeps the legacy permissive
     * schema ({@code additionalProperties:true}) and skips schema validation, which is
     * required for MCP/custom tools whose schemas are owned elsewhere.
     */
    default String inputSchema() {
        return null;
    }

    /**
     * Execute the tool with the given arguments and context.
     *
     * @param arguments the tool input arguments as a map
     * @param context   the execution context (session, working dir, permissions)
     * @return the result of the tool execution
     */
    ToolResult execute(Map<String, Object> arguments, ToolExecutionContext context);
}
