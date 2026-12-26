package uct8086.ai.core.context;

import java.util.List;

/**
 * Deterministic, dependency-free token estimation used by context compression
 * (trigger threshold, archive budget, summary cap and assembly budget).
 *
 * <p>This is an <strong>approximation</strong> (no tokenizer dependency such as tiktoken):
 * <ul>
 *   <li>CJK / Han / Kana / Hangul / full-width / CJK punctuation characters: ~1.5 chars
 *       per token (tokens = ceil(cjkChars / 1.5));</li>
 *   <li>all other characters (ASCII letters/digits/punctuation/spaces): ~4 chars per
 *       token (tokens = ceil(otherChars / 4));</li>
 *   <li>each chat message adds {@value #MESSAGE_OVERHEAD_TOKENS} tokens for role and
 *       message framing overhead.</li>
 * </ul>
 * The same input always yields the same result, so trigger/assembly behavior and tests
 * are reproducible. Real provider tokenizers differ by model/language; see
 * docs/context-compression.md for the documented approximation boundary.
 */
public final class TokenEstimator {

    /** Per-message framing overhead (role + delimiters) in tokens. */
    public static final int MESSAGE_OVERHEAD_TOKENS = 4;

    private TokenEstimator() {
    }

    /** Estimate tokens for plain text; {@code null}/empty yields 0. */
    public static int estimate(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        int i = 0;
        while (i < text.length()) {
            int cp = text.codePointAt(i);
            int width = Character.charCount(cp);
            if (isCjkLike(cp)) {
                cjk++;
            } else {
                other += width;
            }
            i += width;
        }
        long cjkTokens = (cjk * 2L + 2L) / 3L; // ceil(cjk / 1.5)
        long otherTokens = (other + 3L) / 4L;  // ceil(other / 4)
        return (int) Math.min(Integer.MAX_VALUE, cjkTokens + otherTokens);
    }

    /** Estimate one chat message including role/framing overhead. */
    public static int estimateMessage(String role, String content) {
        int base = MESSAGE_OVERHEAD_TOKENS + estimate(content);
        if (role != null && !role.isBlank()) {
            base += estimate(role.trim());
        }
        return base;
    }

    /** Estimate a list of message contents (role overhead per message). */
    public static int estimateMessages(List<String> contents) {
        if (contents == null || contents.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (String content : contents) {
            total += MESSAGE_OVERHEAD_TOKENS + estimate(content);
        }
        return total;
    }

    /** True for characters approximated at ~1.5 chars/token. */
    public static boolean isCjkLike(int codePoint) {
        Character.UnicodeScript script = Character.UnicodeScript.of(codePoint);
        if (script == Character.UnicodeScript.HAN
                || script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA
                || script == Character.UnicodeScript.HANGUL) {
            return true;
        }
        // CJK punctuation (。、「」etc.) and full-width forms (，！？ etc.)
        return (codePoint >= 0x3000 && codePoint <= 0x303F)
                || (codePoint >= 0xFF00 && codePoint <= 0xFFEF);
    }
}
