package uct8086.ai.memory.support;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Pure, deterministic helpers for memory content: normalization, SHA-256 content hash and
 * secret/credential detection.
 *
 * <p>Memory is data, not instructions, and secrets must never be stored in it. Any content
 * matching common credential shapes is rejected before it reaches MySQL or the vector index.
 * This class intentionally has no Spring dependencies so it is trivial to unit test.
 */
@Component
public class MemorySanitizer {

    /** Patterns that strongly indicate a credential / secret. */
    private static final List<Pattern> SECRET_PATTERNS = List.of(
            // OpenAI-style secret keys (also covers DeepSeek-style prefixes)
            Pattern.compile("(?i)\\bsk-[A-Za-z0-9_-]{8,}"),
            // Bearer tokens / Authorization headers
            Pattern.compile("(?i)\\bbearer\\s+[A-Za-z0-9._~+/=-]{8,}"),
            // AWS access key ids
            Pattern.compile("\\bAKIA[0-9A-Z]{16}\\b"),
            // GitHub personal access tokens
            Pattern.compile("\\bgh[pousr]_[A-Za-z0-9]{20,}\\b"),
            // Slack tokens
            Pattern.compile("\\bxox[baprs]-[A-Za-z0-9-]{10,}\\b"),
            // PEM private keys
            Pattern.compile("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----"),
            // key/value style secrets, e.g. password=..., api_key: ...
            Pattern.compile("(?i)\\b(?:password|passwd|pwd|secret|api[_-]?key|access[_-]?token|auth[_-]?token|client[_-]?secret)\\s*[:=]\\s*\\S{3,}"),
            // Long hexadecimal strings (hashes/API secrets; 32+ hex chars)
            Pattern.compile("\\b[A-Fa-f0-9]{32,}\\b")
    );

    /**
     * Candidate high-entropy token: a long run of base64/URL-safe characters without spaces.
     * Matches are then checked for digit/letter mix and Shannon entropy to avoid false
     * positives on ordinary long words or paths.
     */
    private static final Pattern HIGH_ENTROPY_CANDIDATE = Pattern.compile("[A-Za-z0-9+/_=-]{40,}");

    private static final double MIN_ENTROPY_BITS_PER_CHAR = 3.5;

    /**
     * Result of validating/normalizing content before a memory write.
     *
     * @param accepted          whether the content may be stored
     * @param reason            rejection reason when {@code accepted == false}
     * @param normalizedContent whitespace-normalized content when accepted
     * @param contentHash       SHA-256 hex of the normalized content when accepted
     */
    public record SanitizeResult(boolean accepted, String reason, String normalizedContent, String contentHash) {
        public static SanitizeResult reject(String reason) {
            return new SanitizeResult(false, reason, null, null);
        }
    }

    /**
     * Normalize memory content: unify line endings, trim, collapse runs of spaces/tabs and
     * collapse 3+ newlines into at most one blank line. Deterministic for identical input.
     */
    public String normalize(String content) {
        if (content == null) {
            return "";
        }
        String normalized = content
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .trim();
        normalized = normalized.replaceAll("[ \\t\\f]+", " ");
        normalized = normalized.replaceAll(" *\\n *", "\n");
        normalized = normalized.replaceAll("\\n{3,}", "\n\n");
        return normalized.trim();
    }

    /**
     * SHA-256 hex digest of the normalized content (64 lowercase hex chars).
     */
    public String hash(String content) {
        String normalized = normalize(content);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(normalized.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandatory in every JVM.
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /**
     * Whether the text contains a credential/secret pattern.
     */
    public boolean containsSecret(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        for (Pattern pattern : SECRET_PATTERNS) {
            if (pattern.matcher(text).find()) {
                return true;
            }
        }
        Matcher candidate = HIGH_ENTROPY_CANDIDATE.matcher(text);
        while (candidate.find()) {
            if (looksLikeHighEntropySecret(candidate.group())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Validate and normalize a candidate memory content. Blank content and secrets are
     * rejected; accepted content returns the normalized text and its content hash.
     */
    public SanitizeResult sanitizeOrReject(String content) {
        if (content == null || content.isBlank()) {
            return SanitizeResult.reject("内容为空，不能保存为记忆");
        }
        if (containsSecret(content)) {
            return SanitizeResult.reject("内容包含疑似密钥/令牌/凭证，已拒绝保存");
        }
        String normalized = normalize(content);
        if (normalized.isBlank()) {
            return SanitizeResult.reject("内容为空，不能保存为记忆");
        }
        return new SanitizeResult(true, null, normalized, hash(normalized));
    }

    private static boolean looksLikeHighEntropySecret(String token) {
        boolean hasDigit = false;
        boolean hasUpper = false;
        boolean hasLower = false;
        boolean hasSymbol = false;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c >= '0' && c <= '9') {
                hasDigit = true;
            } else if (c >= 'A' && c <= 'Z') {
                hasUpper = true;
            } else if (c >= 'a' && c <= 'z') {
                hasLower = true;
            } else if (c == '+' || c == '/' || c == '=' || c == '_' || c == '-') {
                hasSymbol = true;
            }
        }
        if (!hasDigit || !hasUpper || !hasLower) {
            return false;
        }
        // Base64-ish secrets often include symbols or are fully mixed-case+digit; require
        // enough character diversity and real entropy to avoid flagging identifiers.
        if (!hasSymbol && token.length() < 48) {
            return false;
        }
        return shannonEntropy(token) >= MIN_ENTROPY_BITS_PER_CHAR;
    }

    private static double shannonEntropy(String s) {
        int[] counts = new int[128];
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 128) {
                counts[c]++;
            }
        }
        double entropy = 0.0;
        for (int count : counts) {
            if (count == 0) {
                continue;
            }
            double p = (double) count / s.length();
            entropy -= p * (Math.log(p) / Math.log(2));
        }
        return entropy;
    }
}
