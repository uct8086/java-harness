package uct8086.ai.core.tools;

import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.tool.AbstractTool;
import uct8086.ai.core.tool.ToolErrorClassifier;
import uct8086.ai.core.tool.ToolSchemas;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Tool for searching file contents using regex.
 * Maps to OpenHarness's Grep tool.
 */
@Component
public class GrepTool extends AbstractTool {

    public GrepTool() {
        super("grep",
              "Search file contents using a regular expression. Returns matching lines with file paths.",
              ToolCategory.SEARCH, true);
    }

    @Override
    public String inputSchema() {
        return ToolSchemas.grep();
    }

    @Override
    protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context) throws Exception {
        String pattern = requireString(arguments, "pattern");
        String filePattern = optionalString(arguments, "file_pattern", "*");
        if (pattern.isBlank()) {
            return ToolResult.error("Argument 'pattern' must not be blank",
                    ToolErrorType.VALIDATION);
        }
        if (pattern.indexOf('\0') >= 0) {
            return ToolResult.error("Argument 'pattern' must not contain NUL bytes",
                    ToolErrorType.VALIDATION);
        }
        if (filePattern == null || filePattern.isBlank()) {
            filePattern = "*";
        }
        if (filePattern.indexOf('\0') >= 0) {
            return ToolResult.error("Argument 'file_pattern' must not contain NUL bytes",
                    ToolErrorType.VALIDATION);
        }
        int maxResults = 100;
        Object maxResultsArg = arguments.get("max_results");
        if (maxResultsArg != null) {
            Integer parsed = parseIntegerStrict(maxResultsArg);
            if (parsed == null) {
                return ToolResult.error("Argument 'max_results' must be an integer",
                        ToolErrorType.VALIDATION);
            }
            if (parsed < 1 || parsed > 5000) {
                return ToolResult.error("Argument 'max_results' must be between 1 and 5000",
                        ToolErrorType.VALIDATION);
            }
            maxResults = parsed;
        }
        final int resultLimit = maxResults;

        Path searchDir;
        try {
            searchDir = WorkspacePathGuard.workspaceRoot(context);
        } catch (WorkspaceBoundaryException e) {
            return ToolResult.error(e.getMessage(), ToolErrorType.PERMISSION_DENIED);
        }

        Pattern regex;
        try {
            regex = Pattern.compile(pattern);
        } catch (Exception e) {
            return ToolResult.error("Invalid regex pattern: " + e.getMessage(),
                    ToolErrorType.VALIDATION);
        }

        List<String> matches = new ArrayList<>();
        String fileRegex = filePattern.replace(".", "\\.").replace("*", ".*");
        Pattern filePatternRegex = Pattern.compile(fileRegex);

        try {
            Files.walkFileTree(searchDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (matches.size() >= resultLimit) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (Files.isSymbolicLink(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    try {
                        if (!file.toRealPath().startsWith(searchDir)) {
                            return FileVisitResult.CONTINUE;
                        }
                    } catch (IOException e) {
                        return FileVisitResult.CONTINUE;
                    }

                    String fileName = file.getFileName().toString();
                    if (!filePatternRegex.matcher(fileName).matches()) {
                        return FileVisitResult.CONTINUE;
                    }

                    // Skip binary/large files
                    if (attrs.size() > 1_000_000) {
                        return FileVisitResult.CONTINUE;
                    }

                    try {
                        List<String> lines = Files.readAllLines(file);
                        for (int i = 0; i < lines.size() && matches.size() < resultLimit; i++) {
                            if (regex.matcher(lines.get(i)).find()) {
                                String relativePath = searchDir.relativize(file).toString()
                                        .replace("\\", "/");
                                matches.add(relativePath + ":" + (i + 1) + ": " + lines.get(i).trim());
                            }
                        }
                    } catch (IOException e) {
                        // Skip unreadable files
                    }

                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(searchDir) && Files.isSymbolicLink(dir)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    String dirName = dir.getFileName() != null ? dir.getFileName().toString() : "";
                    // Skip common ignored directories
                    if (dirName.equals(".git") || dirName.equals("node_modules") ||
                        dirName.equals("target") || dirName.equals("build") ||
                        dirName.equals(".idea") || dirName.equals("__pycache__")) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            return ToolResult.error("Failed to search: " + e.getMessage(),
                    ToolErrorClassifier.classify(e));
        }

        if (matches.isEmpty()) {
            return ToolResult.success("No matches found for pattern: " + pattern);
        }

        StringWriter sw = new StringWriter();
        sw.write("Found " + matches.size() + " matches:\n\n");
        for (String match : matches) {
            sw.write(match);
            sw.write("\n");
        }
        return ToolResult.success(sw.toString());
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
