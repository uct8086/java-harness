package uct8086.ai.common.approval;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ApprovalArgumentsSanitizerTest {

    @Test
    void redactsSensitiveKeysAndPreservesSafeOnes() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("command", "echo hi");
        args.put("path", "src/App.java");
        args.put("password", "super-secret-password");
        args.put("apiKey", "sk-123456");
        args.put("access_token", "tok-abc");
        args.put("nested", Map.of("authorization", "Bearer xyz"));

        Map<String, Object> safe = ApprovalArgumentsSanitizer.sanitize(args);

        assertThat(safe).containsEntry("command", "echo hi");
        assertThat(safe).containsEntry("path", "src/App.java");
        assertThat(safe).containsEntry("password", "***");
        assertThat(safe).containsEntry("apiKey", "***");
        assertThat(safe).containsEntry("access_token", "***");
        assertThat(String.valueOf(safe.get("nested"))).doesNotContain("Bearer").contains("***");
        assertThat(safe.values().toString()).doesNotContain("super-secret-password")
                .doesNotContain("sk-123456").doesNotContain("tok-abc");
    }

    @Test
    void truncatesLongValuesAndBoundsTotalSize() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("content", "x".repeat(500));
        for (int i = 0; i < 40; i++) {
            args.put("k" + i, "y".repeat(250));
        }

        Map<String, Object> safe = ApprovalArgumentsSanitizer.sanitize(args);

        assertThat(String.valueOf(safe.get("content"))).endsWith("...")
                .hasSizeLessThanOrEqualTo(ApprovalArgumentsSanitizer.MAX_VALUE_CHARS + 3);
        assertThat(safe.size()).isLessThanOrEqualTo(ApprovalArgumentsSanitizer.MAX_ENTRIES + 1);
        assertThat(safe).containsKey("_truncated");
        int total = 0;
        for (Object value : safe.values()) {
            total += String.valueOf(value).length();
        }
        assertThat(total).isLessThanOrEqualTo(
                ApprovalArgumentsSanitizer.MAX_TOTAL_CHARS
                        + ApprovalArgumentsSanitizer.MAX_ENTRIES * 3 + 50);
    }

    @Test
    void nullOrEmptyMapYieldsEmptyMap() {
        assertThat(ApprovalArgumentsSanitizer.sanitize(null)).isEmpty();
        assertThat(ApprovalArgumentsSanitizer.sanitize(Map.of())).isEmpty();
    }
}
