package uct8086.ai.memory.support;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MemorySanitizerTest {

    private MemorySanitizer sanitizer;

    @BeforeEach
    void setUp() {
        sanitizer = new MemorySanitizer();
    }

    @Test
    void normalizeNormalizesLineEndingsAndWhitespace() {
        String raw = "  第一行\t\t内容  \r\n\r\n\r\n第二行   \r\n";
        assertThat(sanitizer.normalize(raw)).isEqualTo("第一行 内容\n\n第二行");
    }

    @Test
    void normalizeHandlesNullAndBlank() {
        assertThat(sanitizer.normalize(null)).isEmpty();
        assertThat(sanitizer.normalize("   \n\t ")).isEmpty();
    }

    @Test
    void hashIsStableAcrossWhitespaceDifferencesAndIsSha256Hex() {
        String h1 = sanitizer.hash("用户偏好 用中文回答");
        String h2 = sanitizer.hash("  用户偏好   用中文回答\n\n");
        assertThat(h1).isEqualTo(h2);
        assertThat(h1).hasSize(64).matches("[0-9a-f]{64}");
    }

    @Test
    void detectsCommonSecretPatterns() {
        assertThat(sanitizer.containsSecret("api key sk-1234567890abcdef")).isTrue();
        assertThat(sanitizer.containsSecret("Authorization: Bearer abcdefgh12345678")).isTrue();
        assertThat(sanitizer.containsSecret("AKIAIOSFODNN7EXAMPLE")).isTrue();
        assertThat(sanitizer.containsSecret("-----BEGIN RSA PRIVATE KEY-----\nabc")).isTrue();
        assertThat(sanitizer.containsSecret("password=supersecret")).isTrue();
        assertThat(sanitizer.containsSecret("api_key: mysecretvalue")).isTrue();
        assertThat(sanitizer.containsSecret("0123456789abcdef0123456789abcdef0123456789abcdef")).isTrue();
        assertThat(sanitizer.containsSecret("AbCdEfGhIjKlMnOpQrStUvWxYz0123456789+/AbCdEfGh")).isTrue();
    }

    @Test
    void acceptsOrdinaryFactsAndPreferences() {
        assertThat(sanitizer.containsSecret("用户偏好用中文回答，技术栈是 Java 21 和 Spring Boot 4。")).isFalse();
        assertThat(sanitizer.containsSecret("The project is called java-harness and uses Maven.")).isFalse();
        assertThat(sanitizer.containsSecret("用户每周五下午做周报，偏好简洁的要点列表。")).isFalse();
    }

    @Test
    void sanitizeOrRejectReturnsNormalizedContentAndHash() {
        MemorySanitizer.SanitizeResult result =
                sanitizer.sanitizeOrReject("  用户偏好  简洁回答  ");
        assertThat(result.accepted()).isTrue();
        assertThat(result.normalizedContent()).isEqualTo("用户偏好 简洁回答");
        assertThat(result.contentHash()).isEqualTo(sanitizer.hash("用户偏好 简洁回答"));
    }

    @Test
    void sanitizeOrRejectRejectsBlankAndSecrets() {
        MemorySanitizer.SanitizeResult blank = sanitizer.sanitizeOrReject("  ");
        assertThat(blank.accepted()).isFalse();
        assertThat(blank.reason()).contains("内容为空");

        MemorySanitizer.SanitizeResult secret = sanitizer.sanitizeOrReject("password=supersecret");
        assertThat(secret.accepted()).isFalse();
        assertThat(secret.reason()).contains("密钥");
        assertThat(secret.normalizedContent()).isNull();
        assertThat(secret.contentHash()).isNull();
    }
}
