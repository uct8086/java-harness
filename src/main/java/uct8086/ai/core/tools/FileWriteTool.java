package uct8086.ai.core.tools;

import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.tool.AbstractTool;
import uct8086.ai.core.tool.ToolErrorClassifier;
import uct8086.ai.core.tool.ToolSchemas;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Tool for writing content to a file.
 * Maps to OpenHarness's Write tool.
 */
@Component
public class FileWriteTool extends AbstractTool {

    private final AtomicFileWriter atomicFileWriter;

    @Autowired(required = false)
    private HarnessProperties properties;

    public FileWriteTool() {
        this(new AtomicFileWriter());
    }

    public FileWriteTool(AtomicFileWriter atomicFileWriter) {
        super("write_file",
              "Write content to a file atomically (same-directory temp file + move). "
                      + "Creates the file if it does not exist, overwrites by default, or appends when append=true.",
              ToolCategory.FILE_IO, false);
        this.atomicFileWriter = atomicFileWriter != null ? atomicFileWriter : new AtomicFileWriter();
    }

    @Override
    public String inputSchema() {
        return ToolSchemas.writeFile();
    }

    @Override
    protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context) throws Exception {
        String filePath = requireString(arguments, "path");
        String content = requireString(arguments, "content");
        boolean append;
        Object appendArg = arguments.get("append");
        if (appendArg == null) {
            append = false;
        } else if (appendArg instanceof Boolean b) {
            append = b;
        } else if (appendArg instanceof String s
                && ("true".equalsIgnoreCase(s.trim()) || "false".equalsIgnoreCase(s.trim()))) {
            append = Boolean.parseBoolean(s.trim());
        } else {
            return ToolResult.error("Argument 'append' must be a boolean",
                    ToolErrorType.VALIDATION);
        }

        Path baseReal;
        Path path;
        try {
            baseReal = WorkspacePathGuard.workspaceRoot(context);
            path = WorkspacePathGuard.resolveAgainst(baseReal, filePath);
        } catch (WorkspaceBoundaryException e) {
            return ToolResult.error(e.getMessage(), boundaryErrorType(e.getMessage()));
        }

        int maxBytes = configuredMaxBytes();
        int contentBytes = content.getBytes(StandardCharsets.UTF_8).length;
        long existingBytes = 0L;
        if (append && Files.exists(path) && Files.isRegularFile(path)) {
            try {
                existingBytes = Files.size(path);
            } catch (IOException ignored) {
                existingBytes = 0L;
            }
        }
        long projected = (append ? existingBytes : 0L) + contentBytes;
        if (projected > maxBytes) {
            return ToolResult.error(
                    "Content exceeds file-write-max-bytes (" + maxBytes + " bytes, projected "
                            + projected + " bytes)",
                    ToolErrorType.VALIDATION);
        }

        // Create parent directories if needed
        Path parent = path.getParent();
        try {
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            if (parent != null) {
                // Re-validate after directory creation (defense against symlink swaps).
                Path parentReal = WorkspacePathGuard.assertRealPathInside(baseReal, parent);
                if (!parentReal.startsWith(baseReal)
                        || !path.toAbsolutePath().normalize().startsWith(parentReal)) {
                    throw new WorkspaceBoundaryException(
                            "Path escapes working directory: " + filePath);
                }
            }
        } catch (WorkspaceBoundaryException e) {
            return ToolResult.error(e.getMessage(), ToolErrorType.PERMISSION_DENIED);
        } catch (IOException e) {
            return ToolResult.error("Failed to create parent directories: " + e.getMessage(),
                    ToolErrorClassifier.classify(e));
        }

        try {
            atomicFileWriter.write(path, content.getBytes(StandardCharsets.UTF_8), append);
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("path", path.toString());
            metadata.put("bytes", contentBytes);
            metadata.put("append", append);
            return ToolResult.success(
                    "File written: " + path + " (" + content.length() + " bytes)", metadata);
        } catch (IOException e) {
            return ToolResult.error("Failed to write file: " + e.getMessage(),
                    ToolErrorClassifier.classify(e));
        }
    }

    private int configuredMaxBytes() {
        int configured = properties != null ? properties.getFileWriteMaxBytes() : 0;
        return configured > 0 ? configured : 1024 * 1024;
    }

    private static ToolErrorType boundaryErrorType(String message) {
        if (message == null) {
            return ToolErrorType.PERMISSION_DENIED;
        }
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("escapes") || lower.contains("path denied")) {
            return ToolErrorType.PERMISSION_DENIED;
        }
        return ToolErrorType.VALIDATION;
    }
}
