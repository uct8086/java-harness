package uct8086.ai.core.tools;

import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.tool.AbstractTool;
import uct8086.ai.core.tool.ToolErrorClassifier;
import uct8086.ai.core.tool.ToolSchemas;
import java.io.IOException;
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
 * Tool for finding files by glob pattern.
 * Maps to OpenHarness's Glob tool.
 */
@Component
public class GlobTool extends AbstractTool {

    public GlobTool() {
        super("glob",
              "Find files matching a glob pattern. Returns matching file paths.",
              ToolCategory.FILE_IO, true);
    }

    @Override
    public String inputSchema() {
        return ToolSchemas.glob();
    }

    @Override
    protected ToolResult doExecute(Map<String, Object> arguments, ToolExecutionContext context) throws Exception {
        String pattern = requireString(arguments, "pattern");
        if (pattern.isBlank()) {
            return ToolResult.error("Argument 'pattern' must not be blank",
                    ToolErrorType.VALIDATION);
        }
        if (pattern.indexOf('\0') >= 0) {
            return ToolResult.error("Argument 'pattern' must not contain NUL bytes",
                    ToolErrorType.VALIDATION);
        }
        int maxResults = 200;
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

        if (escapesWorkingDirectory(pattern)) {
            return ToolResult.error(
                    "Pattern must be relative and stay within the working directory: " + pattern,
                    ToolErrorType.PERMISSION_DENIED);
        }
        Path searchDir;
        try {
            searchDir = WorkspacePathGuard.workspaceRoot(context);
        } catch (WorkspaceBoundaryException e) {
            return ToolResult.error(e.getMessage(), ToolErrorType.PERMISSION_DENIED);
        }

        // Convert glob pattern to regex
        String regex = pattern
                .replace(".", "\\.")
                .replace("**", "<<<GLOBSTAR>>>")
                .replace("*", "[^/\\\\]*")
                .replace("?", "[^/\\\\]?")
                .replace("<<<GLOBSTAR>>>", ".*");
        Pattern compiledPattern = Pattern.compile(regex);

        List<String> matches = new ArrayList<>();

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

                    String relativePath = searchDir.relativize(file).toString().replace("\\", "/");
                    if (compiledPattern.matcher(relativePath).matches() ||
                        compiledPattern.matcher(file.getFileName().toString()).matches()) {
                        matches.add(relativePath);
                    }

                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(searchDir) && Files.isSymbolicLink(dir)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    String dirName = dir.getFileName() != null ? dir.getFileName().toString() : "";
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
            return ToolResult.success("No files found matching: " + pattern);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Found ").append(matches.size()).append(" files:\n\n");
        matches.forEach(m -> sb.append(m).append("\n"));
        return ToolResult.success(sb.toString());
    }

    private static boolean escapesWorkingDirectory(String pattern) {
        if (pattern == null || pattern.startsWith("/") || pattern.startsWith("\\")
                || pattern.matches("^[A-Za-z]:.*")) {
            return true;
        }
        for (String segment : pattern.split("[/\\\\]")) {
            if ("..".equals(segment)) {
                return true;
            }
        }
        return false;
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
