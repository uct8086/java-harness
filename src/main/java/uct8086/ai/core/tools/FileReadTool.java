package uct8086.ai.core.tools;

import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.tool.AbstractTool;
import uct8086.ai.core.tool.ToolErrorClassifier;
import uct8086.ai.core.tool.ToolSchemas;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Tool for reading file contents.
 * Maps to OpenHarness's Read tool.
 */
@Component
public class FileReadTool extends AbstractTool {

    public FileReadTool() {
        super("read_file",
              "Read the contents of a file. Returns the file content as text.",
              ToolCategory.FILE_IO, true);
    }

    @Override
    public String inputSchema() {
        return ToolSchemas.readFile();
    }

    @Override
    protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context) throws Exception {
        String filePath = requireString(arguments, "path");
        int maxLines = 2000;
        Object maxLinesArg = arguments.get("max_lines");
        if (maxLinesArg != null) {
            Integer parsed = parseIntegerStrict(maxLinesArg);
            if (parsed == null) {
                return ToolResult.error("Argument 'max_lines' must be an integer",
                        ToolErrorType.VALIDATION);
            }
            if (parsed < 1 || parsed > 10000) {
                return ToolResult.error("Argument 'max_lines' must be between 1 and 10000",
                        ToolErrorType.VALIDATION);
            }
            maxLines = parsed;
        }

        Path path;
        try {
            path = WorkspacePathGuard.resolve(filePath, context);
        } catch (WorkspaceBoundaryException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(java.util.Locale.ROOT);
            ToolErrorType type = msg.contains("escapes") || msg.contains("denied")
                    ? ToolErrorType.PERMISSION_DENIED : ToolErrorType.VALIDATION;
            return ToolResult.error(e.getMessage(), type);
        }

        if (!Files.exists(path)) {
            return ToolResult.error("File not found: " + path, ToolErrorType.NOT_FOUND);
        }
        if (!Files.isRegularFile(path)) {
            return ToolResult.error("Not a regular file: " + path, ToolErrorType.VALIDATION);
        }
        if (!Files.isReadable(path)) {
            return ToolResult.error("File is not readable: " + path,
                    ToolErrorType.PERMISSION_DENIED);
        }

        try {
            String content = Files.readString(path);
            // Truncate if too long
            if (content.length() > maxLines * 100) {
                content = content.substring(0, maxLines * 100) + "\n... (truncated)";
            }
            return ToolResult.success(content);
        } catch (IOException e) {
            return ToolResult.error("Failed to read file: " + e.getMessage(),
                    ToolErrorClassifier.classify(e));
        }
    }

    private static Integer parseIntegerStrict(Object raw) {
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.rint(d)) {
                return null;
            }
            return n.intValue();
        }
        try {
            return Integer.parseInt(raw.toString().trim());
        } catch (Exception e) {
            return null;
        }
    }
}
