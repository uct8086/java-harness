package uct8086.ai.sandbox;

import java.io.ByteArrayInputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BoundedOutputReaderTest {

    private static final Charset CHARSET = Charset.defaultCharset();

    @Test
    void normalizesLineEndingsAndKeepsLinesUnderLimit() {
        byte[] input = "alpha\r\nbeta\rgamma\n".getBytes(CHARSET);
        BoundedOutputReader reader = new BoundedOutputReader(new ByteArrayInputStream(input), 1024);

        reader.read();

        assertThat(reader.output()).isEqualTo("alpha\nbeta\ngamma");
        assertThat(reader.truncated()).isFalse();
    }

    @Test
    void truncatesAtLineBoundaryAndFlagsTruncation() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            sb.append("line-").append(i).append("-xxxxxxxxxx\n");
        }
        byte[] input = sb.toString().getBytes(CHARSET);
        BoundedOutputReader reader = new BoundedOutputReader(new ByteArrayInputStream(input), 80);

        reader.read();

        assertThat(reader.truncated()).isTrue();
        assertThat(reader.output().length()).isLessThanOrEqualTo(80);
        assertThat(reader.output()).startsWith("line-0-");
        assertThat(reader.output()).doesNotContain("line-99-");
    }

    @Test
    void emptyStreamYieldsEmptyOutput() {
        BoundedOutputReader reader = new BoundedOutputReader(
                new ByteArrayInputStream(new byte[0]), 10);

        reader.read();

        assertThat(reader.output()).isEmpty();
        assertThat(reader.truncated()).isFalse();
    }
}
