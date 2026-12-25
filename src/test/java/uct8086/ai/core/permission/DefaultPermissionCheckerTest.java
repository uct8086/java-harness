package uct8086.ai.core.permission;

import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import uct8086.ai.common.enums.PermissionDecision;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.model.PermissionResult;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.core.config.HarnessProperties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies server-side READ_ONLY enforcement: the decision comes from the tool's own
 * {@code isReadOnly()} metadata, never from model-supplied {@code __read_only} arguments.
 */
class DefaultPermissionCheckerTest {

    private DefaultPermissionChecker checker;

    @BeforeEach
    void setUp() {
        checker = new DefaultPermissionChecker(new HarnessProperties());
    }

    private static ToolExecutionContext context(PermissionMode mode) {
        return new ToolExecutionContext("s1", Path.of("."), mode);
    }

    @Test
    void readOnlyModeAllowsConfirmedReadOnlyTool() {
        PermissionResult result = checker.check("read_file", Map.of("path", "a.txt"),
                context(PermissionMode.READ_ONLY), true);

        assertThat(result.decision()).isEqualTo(PermissionDecision.ALLOWED);
    }

    @Test
    void forgedReadOnlyArgumentCannotBypassReadOnlyMode() {
        Map<String, Object> forgedArgs = Map.of(
                "path", "a.txt",
                "content", "x",
                "__read_only", true);

        PermissionResult withMetadata = checker.check("write_file", forgedArgs,
                context(PermissionMode.READ_ONLY), false);
        PermissionResult withoutMetadata = checker.check("write_file", forgedArgs,
                context(PermissionMode.READ_ONLY));

        assertThat(withMetadata.isDenied()).isTrue();
        assertThat(withoutMetadata.isDenied()).isTrue();
    }

    @Test
    void unknownOrMcpToolIsConservativelyDeniedInReadOnlyMode() {
        PermissionResult mcp = checker.check("mcp_demo", Map.of("__read_only", true),
                context(PermissionMode.READ_ONLY), false);
        PermissionResult unknown = checker.check("some_tool", Map.of(),
                context(PermissionMode.READ_ONLY));

        assertThat(mcp.isDenied()).isTrue();
        assertThat(unknown.isDenied()).isTrue();
    }

    @Test
    void planModeDeniesEveryToolEvenReadOnly() {
        assertThat(checker.check("read_file", Map.of("path", "a.txt"),
                context(PermissionMode.PLAN_MODE), true).isDenied()).isTrue();
        assertThat(checker.check("write_file", Map.of("path", "a.txt"),
                context(PermissionMode.PLAN_MODE), false).isDenied()).isTrue();
    }

    @Test
    void autoModeAllowsEveryTool() {
        assertThat(checker.check("read_file", Map.of(), context(PermissionMode.AUTO), true).isAllowed()).isTrue();
        assertThat(checker.check("write_file", Map.of(), context(PermissionMode.AUTO), false).isAllowed()).isTrue();
    }

    @Test
    void defaultModeKeepsAskUserBehaviorAndIgnoresForgedReadOnlyFlag() {
        PermissionResult write = checker.check("write_file",
                Map.of("path", "a.txt", "content", "x", "__read_only", true),
                context(PermissionMode.DEFAULT), false);
        PermissionResult read = checker.check("read_file",
                Map.of("path", "a.txt"), context(PermissionMode.DEFAULT), true);

        assertThat(write.decision()).isEqualTo(PermissionDecision.ASK_USER);
        assertThat(read.decision()).isEqualTo(PermissionDecision.ASK_USER);
    }

    @Test
    void defaultModeDangerousCommandStillDeniedDespiteForgedReadOnlyFlag() {
        PermissionResult result = checker.check("bash",
                Map.of("command", "rm -rf /", "__read_only", true),
                context(PermissionMode.DEFAULT), false);

        assertThat(result.isDenied()).isTrue();
    }
}
