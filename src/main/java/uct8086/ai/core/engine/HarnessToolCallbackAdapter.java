package uct8086.ai.core.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.tool.HarnessTool;
import uct8086.ai.core.tool.ToolErrorClassifier;
import uct8086.ai.core.tool.ToolExecutionService;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

/**
 * Adapts a {@link HarnessTool} to Spring AI's {@link ToolCallback} interface.
 * Routes tool execution through {@link ToolExecutionService} for permission + hooks.
 *
 * <p>The execution context is bound per-instance (not via ThreadLocal), because
 * Spring AI may execute tool callbacks on a different thread (e.g. the streaming
 * path schedules tool execution on {@code Schedulers.boundedElastic()}).
 * Each request builds its own adapters, so an instance field is request-scoped and
 * thread-safe regardless of which thread invokes {@link #call(String)}.
 */
public class HarnessToolCallbackAdapter implements ToolCallback {

    private static final Logger log = LoggerFactory.getLogger(HarnessToolCallbackAdapter.class);

    private static final ObjectMapper objectMapper = new ObjectMapper();

    private final HarnessTool tool;
    private final ToolExecutionService executionService;
    private final ToolDefinition toolDefinition;
    private final ToolExecutionContext context;

    public HarnessToolCallbackAdapter(HarnessTool tool, ToolExecutionService executionService,
            ToolExecutionContext context) {
        this.tool = tool;
        this.executionService = executionService;
        this.context = context;
        this.toolDefinition = ToolDefinition.builder()
                .name(tool.getName())
                .description(tool.getDescription())
                .inputSchema(generateInputSchema())
                .build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return toolDefinition;
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return ToolMetadata.builder()
                .returnDirect(false)
                .build();
    }

    @Override
    public String call(String toolInput) {
        log.debug("Tool callback invoked: {}", tool.getName());

        ToolExecutionContext context = this.context;
        if (context == null) {
            context = new ToolExecutionContext("default", null, PermissionMode.AUTO);
            log.warn("No execution context bound for tool '{}', using default", tool.getName());
        }

        Map<String, Object> arguments;
        try {
            arguments = parseArguments(toolInput);
        } catch (Exception e) {
            log.warn("Failed to parse tool arguments: tool={} errorType=VALIDATION error={}",
                    tool.getName(), e.getClass().getSimpleName());
            return formatError(ToolErrorType.VALIDATION,
                    "Invalid tool arguments: malformed JSON");
        }

        try {
            ToolResult result = executionService.execute(tool.getName(), arguments, context);
            if (result == null) {
                return formatError(ToolErrorType.INTERNAL, "Tool returned no result");
            }
            if (!result.isError()) {
                return result.output() == null ? "" : result.output();
            }
            ToolErrorType effective = ToolErrorClassifier.effectiveType(
                    result.errorType(), result.output());
            return formatError(effective, result.output());
        } catch (Exception e) {
            ToolErrorType type = ToolErrorClassifier.classify(e);
            log.warn("Tool execution failed: tool={} errorType={} retryable={} error={}",
                    tool.getName(), type, type.isRetryable(), e.getMessage());
            return formatError(type, e.getMessage() == null
                    ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseArguments(String toolInput) throws JsonProcessingException {
        if (toolInput == null || toolInput.isBlank()) {
            return Map.of();
        }
        return objectMapper.readValue(toolInput, Map.class);
    }

    /**
     * Generate a JSON schema for the tool input.
     * Uses the tool's strict schema when declared, otherwise keeps the legacy
     * permissive schema (compatibility for custom/MCP tools without a schema).
     */
    private String generateInputSchema() {
        String declared = tool.inputSchema();
        if (declared != null && !declared.isBlank()) {
            return declared;
        }
        return """
            {
                "type": "object",
                "properties": {},
                "additionalProperties": true
            }""";
    }

    static String formatError(ToolErrorType type, String message) {
        ToolErrorType effective = type == null ? ToolErrorType.UNKNOWN : type;
        String text = message == null ? "" : message;
        String tag = "[errorType=" + effective.name()
                + ", retryable=" + effective.isRetryable() + "]";
        if (text.startsWith("Error:")) {
            return text + " " + tag;
        }
        return "Error: " + tag + " " + text;
    }
}
