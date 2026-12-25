package uct8086.ai.core.tool;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.file.NoSuchFileException;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.exception.PermissionDeniedException;
import uct8086.ai.common.exception.ToolExecutionException;
import uct8086.ai.core.tools.WorkspaceBoundaryException;

class ToolErrorClassifierTest {

    @Test
    void classifiesTransientExceptionsAndMessages() {
        assertThat(ToolErrorClassifier.classify(new TimeoutException("slow")))
                .isEqualTo(ToolErrorType.TRANSIENT);
        assertThat(ToolErrorClassifier.classify(new SocketTimeoutException("read timeout")))
                .isEqualTo(ToolErrorType.TRANSIENT);
        assertThat(ToolErrorClassifier.classify(new ConnectException("Connection refused")))
                .isEqualTo(ToolErrorType.TRANSIENT);
        assertThat(ToolErrorClassifier.classify(new IOException("disk temporary failure")))
                .isEqualTo(ToolErrorType.TRANSIENT);
        assertThat(ToolErrorClassifier.classifyMessage("HTTP 429 Too Many Requests"))
                .isEqualTo(ToolErrorType.TRANSIENT);
        assertThat(ToolErrorClassifier.classifyMessage("Error calling tool: 503 Service Unavailable"))
                .isEqualTo(ToolErrorType.TRANSIENT);
        assertThat(ToolErrorClassifier.classifyMessage("Command timed out after 120 seconds"))
                .isEqualTo(ToolErrorType.TRANSIENT);
        assertThat(ToolErrorClassifier.classifyMessage("Rate limit exceeded"))
                .isEqualTo(ToolErrorType.TRANSIENT);
        assertThat(ToolErrorClassifier.classifyMessage("MCP connection reset by peer"))
                .isEqualTo(ToolErrorType.TRANSIENT);
        assertThat(ToolErrorType.TRANSIENT.isRetryable()).isTrue();
    }

    @Test
    void classifiesValidationPermissionNotFoundAndBusiness() {
        assertThat(ToolErrorClassifier.classify(new IllegalArgumentException("bad value")))
                .isEqualTo(ToolErrorType.VALIDATION);
        assertThat(ToolErrorClassifier.classifyMessage("Missing required argument: command"))
                .isEqualTo(ToolErrorType.VALIDATION);
        assertThat(ToolErrorClassifier.classifyMessage("Unknown argument: password"))
                .isEqualTo(ToolErrorType.VALIDATION);
        assertThat(ToolErrorClassifier.classifyMessage("Invalid regex pattern: ["))
                .isEqualTo(ToolErrorType.VALIDATION);

        assertThat(ToolErrorClassifier.classify(new PermissionDeniedException("bash", "no")))
                .isEqualTo(ToolErrorType.PERMISSION_DENIED);
        assertThat(ToolErrorClassifier.classify(new WorkspaceBoundaryException(
                "Path escapes working directory: ../x")))
                .isEqualTo(ToolErrorType.PERMISSION_DENIED);
        assertThat(ToolErrorClassifier.classifyMessage("Permission denied for tool 'x'"))
                .isEqualTo(ToolErrorType.PERMISSION_DENIED);

        assertThat(ToolErrorClassifier.classify(new NoSuchFileException("missing")))
                .isEqualTo(ToolErrorType.NOT_FOUND);
        assertThat(ToolErrorClassifier.classify(new FileNotFoundException("gone")))
                .isEqualTo(ToolErrorType.NOT_FOUND);
        assertThat(ToolErrorClassifier.classifyMessage("File not found: a.txt"))
                .isEqualTo(ToolErrorType.NOT_FOUND);

        assertThat(ToolErrorClassifier.classifyMessage("Memory already exists in conflict"))
                .isEqualTo(ToolErrorType.BUSINESS);
        assertThat(ToolErrorClassifier.classifyMessage("No memory found matching fact: x"))
                .isEqualTo(ToolErrorType.BUSINESS);
        assertThat(ToolErrorClassifier.classifyMessage("Multiple memories match; specify id"))
                .isEqualTo(ToolErrorType.BUSINESS);
        assertThat(ToolErrorClassifier.classifyMessage("invocation already running"))
                .isEqualTo(ToolErrorType.BUSINESS);
    }

    @Test
    void unknownErrorsAreConservativeAndNeverRetryable() {
        assertThat(ToolErrorClassifier.classify(new RuntimeException("something odd happened")))
                .isEqualTo(ToolErrorType.UNKNOWN);
        assertThat(ToolErrorClassifier.classifyMessage("weird failure"))
                .isEqualTo(ToolErrorType.UNKNOWN);
        assertThat(ToolErrorClassifier.classify((Throwable) null))
                .isEqualTo(ToolErrorType.UNKNOWN);
        for (ToolErrorType type : ToolErrorType.values()) {
            if (type != ToolErrorType.TRANSIENT) {
                assertThat(type.isRetryable()).as("type %s", type).isFalse();
            }
        }
    }

    @Test
    void walksCauseChainAndWrapsToolExecutionException() {
        ToolExecutionException wrapped = new ToolExecutionException("mcp_tool", "call failed",
                new ConnectException("Connection refused"));
        assertThat(ToolErrorClassifier.classify(wrapped)).isEqualTo(ToolErrorType.TRANSIENT);

        ToolExecutionException validation = new ToolExecutionException("bash",
                "Missing required argument: command");
        assertThat(ToolErrorClassifier.classify(validation)).isEqualTo(ToolErrorType.VALIDATION);
    }
}
