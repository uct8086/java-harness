package uct8086.ai.core.tools;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies workspace boundary enforcement for read_file / write_file / glob / grep:
 * normal in-workspace access still works, while {@code ..} traversal, absolute paths
 * outside the workspace and symbolic-link escapes are rejected with clear ToolResult
 * errors, and empty/non-existing working directories fail closed.
 */
class FileToolPathBoundaryTest {

    private final FileReadTool readTool = new FileReadTool();
    private final FileWriteTool writeTool = new FileWriteTool();
    private final GlobTool globTool = new GlobTool();
    private final GrepTool grepTool = new GrepTool();

    private static ToolExecutionContext ctx(Path workDir) {
        return new ToolExecutionContext("s1", workDir, PermissionMode.AUTO);
    }

    private static Path tryCreateSymlink(Path link, Path target) {
        try {
            return Files.createSymbolicLink(link, target);
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ read

    @Test
    void readAllowsRelativeAbsoluteAndNestedPathsInsideWorkspace(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("a.txt"), "hello-a");
        Files.createDirectories(base.resolve("sub"));
        Files.writeString(base.resolve("sub/b.txt"), "hello-b");

        ToolResult relative = readTool.execute(Map.of("path", "a.txt"), ctx(base));
        ToolResult nested = readTool.execute(Map.of("path", "sub/b.txt"), ctx(base));
        ToolResult absoluteInside = readTool.execute(
                Map.of("path", base.resolve("a.txt").toAbsolutePath().toString()), ctx(base));

        assertThat(relative.isError()).isFalse();
        assertThat(relative.output()).isEqualTo("hello-a");
        assertThat(nested.output()).isEqualTo("hello-b");
        assertThat(absoluteInside.isError()).isFalse();
        assertThat(absoluteInside.output()).isEqualTo("hello-a");
    }

    @Test
    void readRejectsDotDotTraversalAndAbsoluteOutsidePaths(@TempDir Path base) throws Exception {
        Path workspace = base.resolve("workspace");
        Files.createDirectories(workspace);
        Path outside = base.resolve("outside.txt");
        Files.writeString(outside, "top-secret");

        ToolResult traversal = readTool.execute(Map.of("path", "../outside.txt"), ctx(workspace));
        ToolResult absolute = readTool.execute(
                Map.of("path", outside.toAbsolutePath().toString()), ctx(workspace));
        ToolResult nestedTraversal = readTool.execute(
                Map.of("path", "sub/../../outside.txt"), ctx(workspace));

        assertThat(traversal.isError()).isTrue();
        assertThat(traversal.output()).contains("escapes working directory");
        assertThat(traversal.output()).doesNotContain("top-secret");
        assertThat(absolute.isError()).isTrue();
        assertThat(absolute.output()).contains("escapes working directory");
        assertThat(nestedTraversal.isError()).isTrue();
        assertThat(nestedTraversal.output()).contains("escapes working directory");
    }

    @Test
    void readRejectsSymlinkEscape(@TempDir Path base) throws Exception {
        Path workspace = base.resolve("workspace");
        Files.createDirectories(workspace);
        Path outside = base.resolve("secret.txt");
        Files.writeString(outside, "symlink-secret");
        Path link = tryCreateSymlink(workspace.resolve("leak.txt"), outside);
        assumeTrue(link != null, "symbolic links are not supported in this environment");

        ToolResult result = readTool.execute(Map.of("path", "leak.txt"), ctx(workspace));

        assertThat(result.isError()).isTrue();
        assertThat(result.output()).contains("escapes working directory");
        assertThat(result.output()).doesNotContain("symlink-secret");
    }

    // ----------------------------------------------------------------- write

    @Test
    void writeCreatesNestedFileInsideWorkspace(@TempDir Path base) throws Exception {
        ToolResult result = writeTool.execute(
                Map.of("path", "nested/dir/out.txt", "content", "written"), ctx(base));

        assertThat(result.isError()).isFalse();
        assertThat(Files.readString(base.resolve("nested/dir/out.txt"))).isEqualTo("written");
    }

    @Test
    void writeRejectsTraversalAbsoluteOutsideAndSymlinkEscapes(@TempDir Path base) throws Exception {
        Path workspace = base.resolve("workspace");
        Files.createDirectories(workspace);
        Path outsideEscape = base.resolve("escape.txt");
        Path outsideAbsolute = base.resolve("absolute.txt");

        ToolResult traversal = writeTool.execute(
                Map.of("path", "../escape.txt", "content", "x"), ctx(workspace));
        ToolResult absolute = writeTool.execute(
                Map.of("path", outsideAbsolute.toAbsolutePath().toString(), "content", "x"),
                ctx(workspace));

        assertThat(traversal.isError()).isTrue();
        assertThat(traversal.output()).contains("escapes working directory");
        assertThat(Files.exists(outsideEscape)).isFalse();
        assertThat(absolute.isError()).isTrue();
        assertThat(absolute.output()).contains("escapes working directory");
        assertThat(Files.exists(outsideAbsolute)).isFalse();

        Path outsideDir = base.resolve("outside-dir");
        Files.createDirectories(outsideDir);
        Path linkDir = tryCreateSymlink(workspace.resolve("link-dir"), outsideDir);
        if (linkDir != null) {
            ToolResult viaSymlinkDir = writeTool.execute(
                    Map.of("path", "link-dir/evil.txt", "content", "x"), ctx(workspace));
            assertThat(viaSymlinkDir.isError()).isTrue();
            assertThat(viaSymlinkDir.output()).contains("escapes working directory");
            assertThat(Files.exists(outsideDir.resolve("evil.txt"))).isFalse();
        }
    }

    // ------------------------------------------------------------ glob/grep

    @Test
    void globAndGrepResultsStayWithinWorkspaceAndRejectEscapingPatterns(@TempDir Path base)
            throws Exception {
        Path workspace = base.resolve("workspace");
        Files.createDirectories(workspace.resolve("sub"));
        Files.writeString(workspace.resolve("a.java"), "needle one");
        Files.writeString(workspace.resolve("sub/b.java"), "needle two");
        Path outsideDir = base.resolve("outside");
        Files.createDirectories(outsideDir);
        Files.writeString(outsideDir.resolve("c.java"), "needle outside");

        ToolResult glob = globTool.execute(Map.of("pattern", "*.java"), ctx(workspace));
        assertThat(glob.isError()).isFalse();
        assertThat(glob.output()).contains("a.java").contains("sub/b.java");
        assertThat(glob.output()).doesNotContain("outside").doesNotContain("c.java");

        ToolResult globTraversal = globTool.execute(Map.of("pattern", "../**"), ctx(workspace));
        assertThat(globTraversal.isError()).isTrue();
        assertThat(globTraversal.output()).contains("within the working directory");

        ToolResult grep = grepTool.execute(Map.of("pattern", "needle"), ctx(workspace));
        assertThat(grep.isError()).isFalse();
        assertThat(grep.output()).contains("a.java").contains("sub/b.java");
        assertThat(grep.output()).doesNotContain("outside").doesNotContain("c.java");

        Path escapeLink = tryCreateSymlink(workspace.resolve("linked.java"),
                outsideDir.resolve("c.java"));
        if (escapeLink != null) {
            ToolResult grepWithLink = grepTool.execute(Map.of("pattern", "needle"), ctx(workspace));
            assertThat(grepWithLink.output()).doesNotContain("linked.java");
            ToolResult globWithLink = globTool.execute(Map.of("pattern", "*.java"), ctx(workspace));
            assertThat(globWithLink.output()).doesNotContain("linked.java");
        }
    }

    // -------------------------------------------------------- invalid workdir

    @Test
    void emptyOrMissingWorkingDirectoryFailsClosedForAllFileTools(@TempDir Path base) {
        Path missing = base.resolve("does-not-exist");
        for (ToolExecutionContext context : new ToolExecutionContext[] {ctx(null), ctx(missing)}) {
            ToolResult read = readTool.execute(Map.of("path", "a.txt"), context);
            ToolResult write = writeTool.execute(Map.of("path", "a.txt", "content", "x"), context);
            ToolResult glob = globTool.execute(Map.of("pattern", "*.java"), context);
            ToolResult grep = grepTool.execute(Map.of("pattern", "x"), context);

            for (ToolResult result : new ToolResult[] {read, write, glob, grep}) {
                assertThat(result.isError()).isTrue();
                assertThat(result.output()).contains("Working directory");
            }
        }
    }
}
