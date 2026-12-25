package uct8086.ai.core.tool;

import uct8086.ai.common.model.ToolDescriptor;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import uct8086.ai.common.enums.ToolCategory;

/**
 * Registry for all available tools in the harness.
 * Maps to OpenHarness's Tool Registry.
 *
 * <p>Tools are registered at startup and can be discovered by name or category.
 * The registry supports dynamic registration for plugins and MCP tools.
 */
@Component
public class ToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);

    private final Map<String, HarnessTool> tools = new ConcurrentHashMap<>();

    /**
     * Register a tool.
     */
    public void register(HarnessTool tool) {
        Objects.requireNonNull(tool, "Tool cannot be null");
        String name = tool.getName();
        if (tools.containsKey(name)) {
            log.warn("Overwriting existing tool: {}", name);
        }
        tools.put(name, tool);
        log.debug("Registered tool: {} ({})", name, tool.getCategory());
    }

    /**
     * Unregister a tool by name.
     */
    public void unregister(String name) {
        HarnessTool removed = tools.remove(name);
        if (removed != null) {
            log.debug("Unregistered tool: {}", name);
        }
    }

    /**
     * Get a tool by name.
     */
    public Optional<HarnessTool> getTool(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    /**
     * Check if a tool exists.
     */
    public boolean hasTool(String name) {
        return tools.containsKey(name);
    }

    /**
     * List all registered tool descriptors.
     */
    public List<ToolDescriptor> listTools() {
        return tools.values().stream()
                .map(HarnessTool::toDescriptor)
                .sorted(Comparator.comparing(ToolDescriptor::name))
                .toList();
    }

    /**
     * List all tool descriptors for a given category.
     */
    public List<ToolDescriptor> listTools(ToolCategory category) {
        return tools.values().stream()
                .filter(t -> t.getCategory() == category)
                .map(HarnessTool::toDescriptor)
                .sorted(Comparator.comparing(ToolDescriptor::name))
                .toList();
    }

    /**
     * Get all registered tool names.
     */
    public Set<String> getToolNames() {
        return Collections.unmodifiableSet(tools.keySet());
    }

    /**
     * Get the count of registered tools.
     */
    public int size() {
        return tools.size();
    }

    /**
     * Get all registered tools.
     */
    public Collection<HarnessTool> getAll() {
        return Collections.unmodifiableCollection(tools.values());
    }

    /** Fallback input schema used for tools that do not declare a strict schema. */
    private static final String PERMISSIVE_SCHEMA = """
            {
                "type": "object",
                "properties": {},
                "additionalProperties": true
            }""";

    /**
     * Deterministic fingerprint entry for one model-facing tool definition.
     * Used to extend the built-in registry hash with dynamic (e.g. MCP) tools.
     */
    public record ToolSchemaEntry(String name, String description, String inputSchema) {
        public ToolSchemaEntry {
            name = name == null ? "" : name;
            description = description == null ? "" : description;
            inputSchema = inputSchema == null || inputSchema.isBlank() ? PERMISSIVE_SCHEMA : inputSchema;
        }
    }

    /**
     * SHA-256 hex over the current built-in tool definitions (name + description +
     * inputSchema + category + readOnly), sorted by tool name. Deterministic regardless
     * of registration order.
     */
    public String toolSchemasHash() {
        return toolSchemasHash(List.of());
    }

    /**
     * SHA-256 hex over built-in tools plus optional extra tool definitions (for example
     * dynamically connected MCP tools), sorted by name. Extra entries never overwrite a
     * built-in tool with the same name.
     */
    public String toolSchemasHash(Collection<ToolSchemaEntry> extraTools) {
        Map<String, String> canonicalByName = new TreeMap<>();
        for (HarnessTool tool : tools.values()) {
            if (tool == null || tool.getName() == null || tool.getName().isBlank()) {
                continue;
            }
            String schema = tool.inputSchema();
            if (schema == null || schema.isBlank()) {
                schema = PERMISSIVE_SCHEMA;
            }
            String category = tool.getCategory() == null ? "" : tool.getCategory().name();
            canonicalByName.put(tool.getName(), tool.getName()
                    + "\n" + (tool.getDescription() == null ? "" : tool.getDescription())
                    + "\n" + schema
                    + "\n" + category
                    + "\n" + tool.isReadOnly());
        }
        if (extraTools != null) {
            for (ToolSchemaEntry entry : extraTools) {
                if (entry == null || entry.name() == null || entry.name().isBlank()) {
                    continue;
                }
                canonicalByName.putIfAbsent(entry.name(), entry.name()
                        + "\n" + entry.description()
                        + "\n" + entry.inputSchema()
                        + "\n" + ""
                        + "\n" + false);
            }
        }
        StringBuilder canonical = new StringBuilder();
        for (Map.Entry<String, String> entry : canonicalByName.entrySet()) {
            canonical.append(entry.getKey()).append('\u0000')
                    .append(entry.getValue()).append('\u001e');
        }
        return ToolIdempotencyKeyGenerator.sha256Hex(canonical.toString());
    }
}
