package uct8086.ai.common.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.Map;
import uct8086.ai.common.enums.ToolErrorType;

/**
 * Result of a tool execution.
 * Maps to OpenHarness's ToolResult pattern.
 *
 * <p>{@code errorType} classifies failures for retry decisions and audit. Legacy
 * constructors/factories remain source- and JSON-compatible (they default to
 * {@link ToolErrorType#UNKNOWN} for errors, which is conservatively non-retryable).
 */
@JsonPropertyOrder({"output", "is_error", "error_type", "metadata"})
public record ToolResult(
        @JsonProperty("output") String output,
        @JsonProperty("is_error") boolean isError,
        @JsonProperty("error_type") ToolErrorType errorType,
        @JsonProperty("metadata") Map<String, Object> metadata
) {
    public ToolResult(String output) {
        this(output, false, null, Map.of());
    }

    public ToolResult(String output, boolean isError) {
        this(output, isError, isError ? ToolErrorType.UNKNOWN : null, Map.of());
    }

    public ToolResult(String output, boolean isError, Map<String, Object> metadata) {
        this(output, isError, isError ? ToolErrorType.UNKNOWN : null,
                metadata == null ? Map.of() : metadata);
    }

    public ToolResult(String output, boolean isError, ToolErrorType errorType,
                      Map<String, Object> metadata) {
        this.output = output;
        this.isError = isError;
        this.errorType = isError
                ? (errorType == null ? ToolErrorType.UNKNOWN : errorType)
                : null;
        this.metadata = metadata == null ? Map.of() : metadata;
    }

    public static ToolResult success(String output) {
        return new ToolResult(output, false, null, Map.of());
    }

    public static ToolResult success(String output, Map<String, Object> metadata) {
        return new ToolResult(output, false, null, metadata);
    }

    public static ToolResult error(String message) {
        return new ToolResult(message, true, ToolErrorType.UNKNOWN, Map.of());
    }

    public static ToolResult error(String message, ToolErrorType errorType) {
        return new ToolResult(message, true, errorType, Map.of());
    }

    public static ToolResult error(String message, Map<String, Object> metadata) {
        return new ToolResult(message, true, ToolErrorType.UNKNOWN, metadata);
    }

    public static ToolResult error(String message, ToolErrorType errorType,
                                   Map<String, Object> metadata) {
        return new ToolResult(message, true, errorType, metadata);
    }

    public static ToolResult error(String message, Map<String, Object> metadata,
                                   ToolErrorType errorType) {
        return new ToolResult(message, true, errorType, metadata);
    }

    /** Convenience: whether this is an error result eligible for automatic retry. */
    @JsonIgnore
    public boolean isRetryableError() {
        return isError && errorType != null && errorType.isRetryable();
    }
}
