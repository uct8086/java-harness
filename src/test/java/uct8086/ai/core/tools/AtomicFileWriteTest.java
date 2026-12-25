package uct8086.ai.core.tools;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.config.HarnessProperties;

/**
 * Verifies write_file atomicity: create/overwrite/append semantics, temp-file cleanup on
 * failure (original preserved), atomic-move fallback, max-bytes enforcement, and basic
 * concurrent writes leaving a complete file with no temp leftovers.
 */
class AtomicFileWriteTest {

    private static ToolExecutionContext ctx(Path base) {
        return new ToolExecutionContext("s1", base, PermissionMode.AUTO);
    }

    private static List<String> tempFiles(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.map(p -> p.getFileName().toString())
                    .filter(name -> name.startsWith(".uct8086-"))
                    .toList();
        }
    }

    @Test
    void createOverwriteAndAppendPreserveSemantics(@TempDir Path base) throws Exception {
        FileWriteTool tool = new FileWriteTool();
        Path file = base.resolve("a.txt");

        ToolResult created = tool.execute(Map.of("path", "a.txt", "content", "hello"), ctx(base));
        assertThat(created.isError()).isFalse();
        assertThat(Files.readString(file)).isEqualTo("hello");

        ToolResult overwritten = tool.execute(
                Map.of("path", "a.txt", "content", "world"), ctx(base));
        assertThat(overwritten.isError()).isFalse();
        assertThat(Files.readString(file)).isEqualTo("world");

        ToolResult appended = tool.execute(
                Map.of("path", "a.txt", "content", "!", "append", true), ctx(base));
        assertThat(appended.isError()).isFalse();
        assertThat(Files.readString(file)).isEqualTo("world!");
        assertThat(tempFiles(base)).isEmpty();
    }

    @Test
    void writeFailureCleansTempAndLeavesOriginalUntouched(@TempDir Path base) throws Exception {
        Path file = base.resolve("a.txt");
        Files.writeString(file, "original");
        AtomicFileWriter failing = new AtomicFileWriter((source, target, atomic) -> {
            throw new IOException("simulated move failure");
        });
        FileWriteTool tool = new FileWriteTool(failing);

        ToolResult result = tool.execute(
                Map.of("path", "a.txt", "content", "new-content"), ctx(base));

        assertThat(result.isError()).isTrue();
        assertThat(result.errorType()).isEqualTo(ToolErrorType.TRANSIENT);
        assertThat(result.output()).contains("simulated move failure");
        assertThat(Files.readString(file)).isEqualTo("original");
        assertThat(tempFiles(base)).isEmpty();
    }

    @Test
    void atomicMoveUnsupportedFallsBackToPlainMove(@TempDir Path base) throws Exception {
        Path file = base.resolve("a.txt");
        List<Boolean> moveAttempts = new ArrayList<>();
        AtomicFileWriter fallback = new AtomicFileWriter((source, target, atomic) -> {
            moveAttempts.add(atomic);
            if (atomic) {
                throw new java.nio.file.AtomicMoveNotSupportedException(
                        source.toString(), target.toString(), "not supported");
            }
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        });
        FileWriteTool tool = new FileWriteTool(fallback);

        ToolResult result = tool.execute(Map.of("path", "a.txt", "content", "fallback-ok"),
                ctx(base));

        assertThat(result.isError()).isFalse();
        assertThat(Files.readString(file)).isEqualTo("fallback-ok");
        assertThat(moveAttempts).containsExactly(true, false);
        assertThat(tempFiles(base)).isEmpty();
    }

    @Test
    void maxBytesAppliesToContentAndAppendProjection(@TempDir Path base) throws Exception {
        HarnessProperties props = new HarnessProperties();
        props.setFileWriteMaxBytes(10);
        FileWriteTool tool = new FileWriteTool();
        ReflectionTestUtils.setField(tool, "properties", props);
        Files.writeString(base.resolve("a.txt"), "12345");

        ToolResult appendTooLarge = tool.execute(
                Map.of("path", "a.txt", "content", "678901", "append", true), ctx(base));
        assertThat(appendTooLarge.isError()).isTrue();
        assertThat(appendTooLarge.errorType()).isEqualTo(ToolErrorType.VALIDATION);
        assertThat(Files.readString(base.resolve("a.txt"))).isEqualTo("12345");

        ToolResult appendOk = tool.execute(
                Map.of("path", "a.txt", "content", "678", "append", true), ctx(base));
        assertThat(appendOk.isError()).isFalse();
        assertThat(Files.readString(base.resolve("a.txt"))).isEqualTo("12345678");

        ToolResult overwriteTooLarge = tool.execute(
                Map.of("path", "a.txt", "content", "x".repeat(11)), ctx(base));
        assertThat(overwriteTooLarge.isError()).isTrue();
        assertThat(overwriteTooLarge.errorType()).isEqualTo(ToolErrorType.VALIDATION);
        assertThat(Files.readString(base.resolve("a.txt"))).isEqualTo("12345678");
    }

    @Test
    void concurrentWritesLeaveCompleteContentAndNoTempFiles(@TempDir Path base) throws Exception {
        FileWriteTool tool = new FileWriteTool();
        Path file = base.resolve("concurrent.txt");
        int threads = 8;
        Set<String> payloads = new HashSet<>();
        for (int i = 0; i < threads; i++) {
            payloads.add(String.valueOf((char) ('A' + i)).repeat(4096) + "END-" + i);
        }
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<ToolResult>> futures = new ArrayList<>();
        List<String> payloadList = new ArrayList<>(payloads);
        try {
            for (int i = 0; i < threads; i++) {
                String payload = payloadList.get(i);
                futures.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return tool.execute(
                            Map.of("path", "concurrent.txt", "content", payload), ctx(base));
                }));
            }
            start.countDown();
            for (Future<ToolResult> future : futures) {
                assertThat(future.get(10, TimeUnit.SECONDS).isError()).isFalse();
            }
        } finally {
            pool.shutdownNow();
        }

        String finalContent = Files.readString(file, StandardCharsets.UTF_8);
        assertThat(payloads).contains(finalContent);
        assertThat(tempFiles(base)).isEmpty();
    }
}
